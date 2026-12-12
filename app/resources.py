"""Process-wide admission controls for expensive API work."""

from __future__ import annotations

import asyncio
import atexit
from collections import deque
import multiprocessing
import os
import signal
import threading
import time
from typing import Callable, TypeVar
import weakref

from .config import (
    DOWNLOAD_REQUESTS_PER_MINUTE,
    MAX_DOWNLOAD_STREAMS,
    MAX_DOWNLOAD_WORKERS,
    MAX_EXTRACT_WORKERS,
    MAX_PARSE_REQUESTS,
    MAX_PREVIEW_STREAMS,
    PARSE_REQUESTS_PER_MINUTE,
    PREVIEW_REQUESTS_PER_MINUTE,
)

T = TypeVar("T")


class ResourceBusy(RuntimeError):
    """Raised when work would have to wait in an application queue."""


class Lease:
    def __init__(self, limiter: "CapacityLimiter") -> None:
        self._limiter = limiter
        self._released = False
        self._lock = threading.Lock()

    def release(self) -> None:
        with self._lock:
            if self._released:
                return
            self._released = True
        self._limiter._release()


class CapacityLimiter:
    """A non-queueing, thread-safe concurrency limit."""

    def __init__(self, capacity: int) -> None:
        if capacity < 1:
            raise ValueError("capacity must be positive")
        self.capacity = capacity
        self._active = 0
        self._lock = threading.Lock()

    def try_acquire(self) -> Lease | None:
        with self._lock:
            if self._active >= self.capacity:
                return None
            self._active += 1
        return Lease(self)

    def _release(self) -> None:
        with self._lock:
            self._active -= 1

    @property
    def active(self) -> int:
        with self._lock:
            return self._active


class SlidingWindowRateLimiter:
    """Small per-client request budget with bounded principal state."""

    def __init__(self, limit: int, window: float = 60.0, max_clients: int = 4096) -> None:
        self._limit = limit
        self._window = window
        self._max_clients = max_clients
        self._events: dict[str, deque[float]] = {}
        self._lock = threading.Lock()

    def allow(self, principal: str, now: float | None = None) -> bool:
        current = time.monotonic() if now is None else now
        cutoff = current - self._window
        with self._lock:
            events = self._events.get(principal)
            if events is None:
                if len(self._events) >= self._max_clients:
                    stale = [key for key, values in self._events.items() if not values or values[-1] <= cutoff]
                    for key in stale:
                        self._events.pop(key, None)
                    if len(self._events) >= self._max_clients:
                        return False
                events = self._events.setdefault(principal, deque())
            while events and events[0] <= cutoff:
                events.popleft()
            if len(events) >= self._limit:
                return False
            events.append(current)
            return True


def _worker_loop(conn) -> None:
    """Run tasks in a persistent process group over a duplex pipe."""
    try:
        if os.name != "nt":
            os.setsid()
        conn.send(("ready", None))
        while True:
            try:
                message = conn.recv()
            except EOFError:
                break
            if message is None:
                break
            fn, args, kwargs, cookie_opts = message
            try:
                if cookie_opts is None:
                    result = fn(*args, **kwargs)
                else:
                    from .cookies import cookie_scope

                    with cookie_scope(cookie_opts):
                        result = fn(*args, **kwargs)
                dirty = threading.active_count() > 1
                conn.send(("result", result, dirty))
                if dirty:
                    break
            except BaseException as exc:
                dirty = threading.active_count() > 1 or isinstance(exc, (KeyboardInterrupt, SystemExit))
                try:
                    from .redaction import redact_text

                    safe_msg = redact_text(str(exc), max_len=240)
                    payload = f"{type(exc).__name__}: {safe_msg}" if safe_msg else type(exc).__name__
                    conn.send(("error", payload, dirty))
                except BaseException:
                    break
                if dirty:
                    break
    except BaseException:
        pass
    finally:
        try:
            conn.close()
        except BaseException:
            pass


class _WarmWorker:
    def __init__(self, process, conn, group_ready: bool = False) -> None:
        self.process = process
        self.conn = conn
        self.group_ready = group_ready
        self.closed = False

    def is_usable(self) -> bool:
        return (
            not self.closed
            and self.process.pid is not None
            and self.process.exitcode is None
            and self.process.is_alive()
        )


def _poll_conn(conn, wait_s: float = 0.0) -> bool:
    try:
        return bool(conn.poll(wait_s))
    except (OSError, ValueError):
        return True


async def _wait_readable(conn, timeout: float) -> bool:
    if timeout <= 0:
        return False
    if _poll_conn(conn, 0.0):
        return True
    if os.name != "nt" and hasattr(conn, "fileno"):
        try:
            fd = conn.fileno()
        except (OSError, ValueError):
            return True
        loop = asyncio.get_running_loop()
        ready = loop.create_future()

        def _on_readable() -> None:
            if not ready.done():
                ready.set_result(True)

        try:
            loop.add_reader(fd, _on_readable)
        except NotImplementedError:
            pass
        else:
            try:
                if _poll_conn(conn, 0.0):
                    return True
                return await asyncio.wait_for(ready, timeout=timeout)
            except asyncio.TimeoutError:
                return False
            finally:
                loop.remove_reader(fd)
    return await asyncio.to_thread(_poll_conn, conn, min(timeout, 0.05))


_POOLS: weakref.WeakSet["ProcessWork"] = weakref.WeakSet()


class ProcessWork:
    """Non-queueing killable warm worker pool for browser, subprocess, and transfer jobs."""

    def __init__(self, capacity: int) -> None:
        self._limiter = CapacityLimiter(capacity)
        self._context = multiprocessing.get_context("spawn")
        self._idle: deque[_WarmWorker] = deque()
        self._idle_lock = threading.Lock()
        self._generation = 0
        _POOLS.add(self)

    async def _spawn_worker(self, deadline: float) -> _WarmWorker:
        parent_conn, child_conn = self._context.Pipe(duplex=True)
        process = self._context.Process(
            target=_worker_loop,
            args=(child_conn,),
            daemon=False,
        )
        try:
            process.start()
        except BaseException:
            parent_conn.close()
            child_conn.close()
            raise
        child_conn.close()
        worker = _WarmWorker(process, parent_conn, group_ready=False)
        try:
            while True:
                exitcode = worker.process.exitcode
                if worker.conn.poll():
                    try:
                        msg = worker.conn.recv()
                    except EOFError:
                        await self._reap_exited(worker.process)
                        raise RuntimeError(f"helper exited without a result ({worker.process.exitcode})")
                    if msg[0] == "ready":
                        worker.group_ready = True
                        return worker
                    raise RuntimeError(f"unexpected helper handshake: {msg[0]!r}")
                if exitcode is not None:
                    if worker.conn.poll():
                        continue
                    await self._reap_exited(worker.process)
                    raise RuntimeError(f"helper exited without a result ({exitcode})")
                remain = deadline - time.monotonic()
                if remain <= 0:
                    raise asyncio.TimeoutError
                await _wait_readable(worker.conn, remain)
        except BaseException:
            await self._discard_worker(worker)
            raise

    async def _acquire_worker(self, deadline: float) -> tuple[_WarmWorker, bool]:
        while True:
            with self._idle_lock:
                worker = self._idle.popleft() if self._idle else None
            if worker is None:
                return await self._spawn_worker(deadline), False
            if worker.is_usable():
                return worker, True
            await self._discard_worker(worker)

    @staticmethod
    async def _reap_exited(process) -> None:
        try:
            await asyncio.to_thread(process.join, 0.1)
        except TypeError:
            await asyncio.to_thread(process.join)

    @staticmethod
    async def _discard_worker(worker: _WarmWorker) -> None:
        worker.closed = True
        try:
            if worker.process.pid is not None and worker.process.is_alive():
                await _terminate_process(worker.process, worker.group_ready)
            elif worker.process.exitcode is not None:
                await ProcessWork._reap_exited(worker.process)
        finally:
            try:
                worker.conn.close()
            except OSError:
                pass

    @staticmethod
    async def _shutdown_worker(worker: _WarmWorker) -> None:
        worker.closed = True
        try:
            try:
                worker.conn.send(None)
            except (BrokenPipeError, EOFError, OSError):
                pass
            try:
                worker.conn.close()
            except OSError:
                pass
            if worker.process.pid is not None:
                await asyncio.to_thread(worker.process.join, 0.2)
                if worker.process.is_alive():
                    await _terminate_process(worker.process, worker.group_ready)
        except BaseException:
            try:
                worker.conn.close()
            except OSError:
                pass
            raise

    def _close_sync(self) -> None:
        with self._idle_lock:
            self._generation += 1
            workers = list(self._idle)
            self._idle.clear()
        for worker in workers:
            worker.closed = True
            try:
                worker.conn.send(None)
            except BaseException:
                pass
            try:
                worker.conn.close()
            except BaseException:
                pass
            try:
                if worker.process.pid is not None:
                    worker.process.join(timeout=0.2)
                    if worker.process.is_alive():
                        if os.name != "nt" and worker.group_ready:
                            try:
                                os.killpg(worker.process.pid, signal.SIGKILL)
                            except ProcessLookupError:
                                pass
                        else:
                            worker.process.kill()
                        worker.process.join(timeout=0.2)
            except BaseException:
                pass

    async def close(self) -> None:
        with self._idle_lock:
            self._generation += 1
            workers = list(self._idle)
            self._idle.clear()
        for worker in workers:
            await self._shutdown_worker(worker)

    async def run(
        self,
        fn: Callable[..., T],
        /,
        *args,
        timeout: float,
        cookie_opts=None,
        **kwargs,
    ) -> T:
        lease = self._limiter.try_acquire()
        if lease is None:
            raise ResourceBusy("服务繁忙，请稍后重试")
        gen = self._generation
        deadline = time.monotonic() + timeout
        worker: _WarmWorker | None = None
        reusable = False
        try:
            worker, reused = await self._acquire_worker(deadline)
            try:
                worker.conn.send((fn, args, kwargs, cookie_opts))
            except (BrokenPipeError, EOFError, OSError):
                if not reused:
                    raise
                await self._discard_worker(worker)
                worker = None
                worker = await self._spawn_worker(deadline)
                worker.conn.send((fn, args, kwargs, cookie_opts))

            while True:
                # Observe exit before draining so a just-sent result is not skipped.
                exitcode = worker.process.exitcode
                if worker.conn.poll():
                    try:
                        msg = worker.conn.recv()
                    except EOFError:
                        await self._reap_exited(worker.process)
                        raise RuntimeError(f"helper exited without a result ({worker.process.exitcode})")
                    kind = msg[0]
                    if kind == "result":
                        result = msg[1]
                        dirty = bool(msg[2]) if len(msg) > 2 else False
                        if not dirty and worker.is_usable():
                            reusable = True
                        return result
                    if kind == "error":
                        err_text = msg[1]
                        dirty = bool(msg[2]) if len(msg) > 2 else False
                        if not dirty and worker.is_usable():
                            reusable = True
                        raise RuntimeError(str(err_text))
                    raise RuntimeError(f"unexpected helper message: {kind!r}")
                if exitcode is not None:
                    if worker.conn.poll():
                        continue
                    await self._reap_exited(worker.process)
                    raise RuntimeError(f"helper exited without a result ({exitcode})")
                remain = deadline - time.monotonic()
                if remain <= 0:
                    raise asyncio.TimeoutError
                await _wait_readable(worker.conn, remain)
        finally:
            try:
                if worker is not None:
                    if reusable:
                        with self._idle_lock:
                            if (
                                self._generation == gen
                                and len(self._idle) < self._limiter.capacity
                                and worker.is_usable()
                            ):
                                self._idle.append(worker)
                                worker = None
                    if worker is not None:
                        await self._discard_worker(worker)
            finally:
                lease.release()


def _shutdown_pools_atexit() -> None:
    for pool in list(_POOLS):
        pool._close_sync()


atexit.register(_shutdown_pools_atexit)


async def _terminate_process(process, group_ready: bool) -> None:
    if os.name == "nt":
        try:
            killer = await asyncio.create_subprocess_exec(
                "taskkill",
                "/PID",
                str(process.pid),
                "/T",
                "/F",
                stdout=asyncio.subprocess.DEVNULL,
                stderr=asyncio.subprocess.DEVNULL,
            )
            await asyncio.wait_for(killer.wait(), timeout=2.0)
        except BaseException:
            process.terminate()
    elif group_ready:
        try:
            os.killpg(process.pid, signal.SIGTERM)
        except ProcessLookupError:
            pass
    else:
        process.terminate()

    await asyncio.to_thread(process.join, 0.5)
    if process.is_alive():
        if os.name != "nt" and group_ready:
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
        else:
            process.kill()
        await asyncio.to_thread(process.join, 0.5)


PARSE_ADMISSION = CapacityLimiter(MAX_PARSE_REQUESTS)
PREVIEW_ADMISSION = CapacityLimiter(MAX_PREVIEW_STREAMS)
DOWNLOAD_TRANSFER_ADMISSION = CapacityLimiter(MAX_DOWNLOAD_STREAMS)
PARSE_RATE = SlidingWindowRateLimiter(PARSE_REQUESTS_PER_MINUTE)
DOWNLOAD_RATE = SlidingWindowRateLimiter(DOWNLOAD_REQUESTS_PER_MINUTE)
PREVIEW_RATE = SlidingWindowRateLimiter(PREVIEW_REQUESTS_PER_MINUTE)
EXTRACT_PROCESS_WORK = ProcessWork(MAX_EXTRACT_WORKERS)
DOWNLOAD_PROCESS_WORK = ProcessWork(MAX_DOWNLOAD_WORKERS)
BROWSER_ADMISSION = CapacityLimiter(1)
