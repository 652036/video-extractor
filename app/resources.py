"""Process-wide admission controls for expensive API work."""

from __future__ import annotations

import asyncio
from collections import deque
from concurrent.futures import Future, ThreadPoolExecutor
import multiprocessing
from multiprocessing.util import Finalize
import os
import signal
import subprocess
import sys
import threading
import time
from typing import Callable, TypeVar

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


def _drain_egress_proxy_threads() -> None:
    """Wait briefly for closing egress proxy handler threads before auditing worker threads."""
    egress_mod = sys.modules.get(f"{__package__}.egress_proxy" if __package__ else "egress_proxy")
    if egress_mod is not None:
        drain = getattr(egress_mod, "drain_egress_proxy_threads", None)
        if callable(drain):
            drain()


def _has_unexpected_threads() -> bool:
    """Return True if any live thread exists outside main and allowlisted background threads."""
    allowed: list[threading.Thread] = [threading.main_thread()]
    egress_mod = sys.modules.get(f"{__package__}.egress_proxy" if __package__ else "egress_proxy")
    if egress_mod is not None:
        allowed.extend(
            thread
            for thread in egress_mod.known_background_threads()
            if isinstance(thread, threading.Thread) and thread.is_alive()
        )
    return any(
        not any(thread is ok for ok in allowed)
        for thread in threading.enumerate()
    )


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
                _drain_egress_proxy_threads()
                dirty = _has_unexpected_threads()
                conn.send(("result", result, dirty))
                if dirty:
                    break
            except BaseException as exc:
                _drain_egress_proxy_threads()
                dirty = _has_unexpected_threads() or isinstance(exc, (KeyboardInterrupt, SystemExit))
                try:
                    from .redaction import redact_text

                    safe_msg = redact_text(str(exc), max_len=240)
                    conn.send(("error", f"{type(exc).__name__}: {safe_msg}", dirty))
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
    def __init__(
        self,
        process,
        conn,
        *,
        child_conn=None,
        start_done: threading.Event | None = None,
    ) -> None:
        self.process = process
        self.conn = conn
        self.child_conn = child_conn
        self.start_done = start_done
        self.group_ready = False
        self.closed = False
        self.close_lock = threading.Lock()
        self.reaped = threading.Event()
        self.io_future: Future | None = None

    def is_usable(self) -> bool:
        return not self.closed and self.process.pid is not None and self.process.is_alive()

    def begin_close(self) -> bool:
        with self.close_lock:
            if self.closed:
                return False
            self.closed = True
            return True


def _consume_exception(fut: asyncio.Future) -> None:
    if not fut.cancelled():
        try:
            fut.exception()
        except BaseException:
            pass


def _terminate_process_sync(process, group_ready: bool) -> None:
    if process.pid is None:
        return
    if os.name != "nt" and group_ready:
        # The session is created by the worker before acknowledging the handshake. The group can
        # still contain descendants even when its leader has already exited.
        try:
            os.killpg(process.pid, signal.SIGTERM)
        except ProcessLookupError:
            pass
        process.join(timeout=0.25)
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
    elif process.is_alive():
        if os.name == "nt":
            try:
                subprocess.run(
                    ["taskkill", "/PID", str(process.pid), "/T", "/F"],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    timeout=2,
                    check=True,
                )
            except (OSError, subprocess.SubprocessError):
                process.terminate()
        else:
            process.terminate()
    process.join(timeout=0.5)
    if process.is_alive():
        process.kill()
        process.join(timeout=0.5)


async def _terminate_process(process, group_ready: bool) -> None:
    await asyncio.to_thread(_terminate_process_sync, process, group_ready)


def _finalize_workers(workers: set[_WarmWorker], lock: threading.Lock) -> None:
    # multiprocessing runs positive-priority finalizers before joining non-daemon children.
    with lock:
        pending = tuple(workers)
        workers.clear()
    for worker in pending:
        if worker.start_done is not None:
            worker.start_done.wait(timeout=1.0)
        if worker.child_conn is not None:
            try:
                worker.child_conn.close()
            except BaseException:
                pass
            worker.child_conn = None
        if worker.begin_close():
            try:
                _terminate_process_sync(worker.process, worker.group_ready)
            finally:
                try:
                    worker.conn.close()
                finally:
                    worker.reaped.set()


async def _finish_cleanup(coro) -> None:
    """Let cleanup finish even if the awaiting caller is cancelled."""
    task = asyncio.create_task(coro)
    cancellation = None
    while not task.done():
        try:
            await asyncio.shield(task)
        except asyncio.CancelledError as exc:
            cancellation = exc
    task.result()
    if cancellation is not None:
        raise cancellation


class ProcessWork:
    """Non-queueing killable warm worker pool for browser, subprocess, and transfer jobs."""

    def __init__(self, capacity: int) -> None:
        self._limiter = CapacityLimiter(capacity)
        self._context = multiprocessing.get_context("spawn")
        self._io_executor = ThreadPoolExecutor(capacity, thread_name_prefix="process-work-io")
        self._reap_executor = ThreadPoolExecutor(capacity, thread_name_prefix="process-work-reap")
        self._idle: deque[_WarmWorker] = deque()
        self._idle_lock = threading.Lock()
        self._workers: set[_WarmWorker] = set()
        self._reap_futures: set[Future] = set()
        self._generation = 0
        Finalize(self, _finalize_workers, (self._workers, self._idle_lock), exitpriority=10)

    async def _pipe_call(self, worker: _WarmWorker, fn: Callable, deadline: float, *args):
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise asyncio.TimeoutError
        # Readability only guarantees the first bytes of a frame. An entire send or recv can
        # block; keep it off the event loop, and kill the pipe peer before waiting on a timed-out IO.
        cf = self._io_executor.submit(fn, *args)
        worker.io_future = cf
        aio_fut = asyncio.wrap_future(cf)
        try:
            return await asyncio.wait_for(asyncio.shield(aio_fut), remaining)
        finally:
            if aio_fut.done():
                _consume_exception(aio_fut)
                worker.io_future = None
            else:
                aio_fut.add_done_callback(_consume_exception)

    async def _receive(self, worker: _WarmWorker, deadline: float):
        try:
            return await self._pipe_call(worker, worker.conn.recv, deadline)
        except asyncio.TimeoutError:
            raise
        except (EOFError, OSError) as exc:
            await asyncio.to_thread(worker.process.join, 0.1)
            raise RuntimeError(f"helper exited without a result ({worker.process.exitcode})") from exc

    def _reap_worker_sync(
        self,
        worker: _WarmWorker,
        release_callbacks: tuple[Callable[[], None], ...] = (),
    ) -> None:
        try:
            if worker.start_done is not None:
                worker.start_done.wait()
            if worker.child_conn is not None:
                try:
                    worker.child_conn.close()
                except BaseException:
                    pass
                worker.child_conn = None
            if worker.begin_close():
                try:
                    if worker.process.pid is not None:
                        _terminate_process_sync(worker.process, worker.group_ready)
                    elif worker.start_done is None:
                        worker.process.join(timeout=0.1)
                finally:
                    try:
                        worker.conn.close()
                    finally:
                        with self._idle_lock:
                            self._workers.discard(worker)
                        worker.reaped.set()
            else:
                worker.reaped.wait()

            io_future = worker.io_future
            if io_future is not None:
                try:
                    io_future.result()
                except BaseException:
                    pass
                worker.io_future = None
        finally:
            for cb in release_callbacks:
                try:
                    cb()
                except BaseException:
                    pass

    def _schedule_reap(
        self,
        worker: _WarmWorker,
        release_callbacks: tuple[Callable[[], None], ...] = (),
    ) -> Future:
        with self._idle_lock:
            fut = self._reap_executor.submit(self._reap_worker_sync, worker, release_callbacks)
            self._reap_futures.add(fut)

        def _discard_future(done: Future) -> None:
            with self._idle_lock:
                self._reap_futures.discard(done)

        fut.add_done_callback(_discard_future)
        return fut

    async def wait_reaped(self) -> None:
        while True:
            with self._idle_lock:
                pending = tuple(f for f in self._reap_futures if not f.done())
            if not pending:
                return
            await asyncio.gather(*(asyncio.wrap_future(fut) for fut in pending), return_exceptions=True)

    async def _spawn_worker(
        self,
        deadline: float,
        generation: int,
        holder: list[_WarmWorker | None],
    ) -> _WarmWorker:
        if time.monotonic() >= deadline:
            raise asyncio.TimeoutError
        parent_conn, child_conn = self._context.Pipe(duplex=True)
        process = self._context.Process(target=_worker_loop, args=(child_conn,), daemon=False)
        start_done = threading.Event()

        # A queued callable may be cancelled without ever running. Signal the
        # reaper from the concurrent future, not from inside process.start().
        try:
            start = self._io_executor.submit(process.start)
        except BaseException:
            parent_conn.close()
            child_conn.close()
            raise
        start.add_done_callback(lambda _: start_done.set())
        try:
            await asyncio.wait_for(asyncio.wrap_future(start), deadline - time.monotonic())
        except BaseException:
            if start_done.is_set():
                if process.pid is not None:
                    child_conn.close()
                    worker = _WarmWorker(process, parent_conn)
                    with self._idle_lock:
                        self._workers.add(worker)
                    holder[0] = worker
                else:
                    parent_conn.close()
                    child_conn.close()
            else:
                worker = _WarmWorker(process, parent_conn, child_conn=child_conn, start_done=start_done)
                with self._idle_lock:
                    self._workers.add(worker)
                holder[0] = worker
            raise
        child_conn.close()
        worker = _WarmWorker(process, parent_conn)
        with self._idle_lock:
            if self._generation != generation:
                holder[0] = worker
                raise RuntimeError("helper pool closed during worker startup")
            self._workers.add(worker)
        holder[0] = worker
        msg = await self._receive(worker, deadline)
        if msg[0] != "ready":
            raise RuntimeError(f"unexpected helper handshake: {msg[0]!r}")
        worker.group_ready = True
        return worker

    async def _acquire_worker(
        self,
        deadline: float,
        generation: int,
        holder: list[_WarmWorker | None],
    ) -> tuple[_WarmWorker, bool]:
        while True:
            with self._idle_lock:
                if self._generation != generation:
                    raise RuntimeError("helper pool closed during worker startup")
                worker = self._idle.popleft() if self._idle else None
            if worker is None:
                return await self._spawn_worker(deadline, generation, holder), False
            if worker.is_usable():
                holder[0] = worker
                return worker, True
            self._schedule_reap(worker)

    async def close(self) -> None:
        with self._idle_lock:
            self._generation += 1
            workers = tuple(self._workers)
            self._idle.clear()
        for worker in workers:
            self._schedule_reap(worker)
        await _finish_cleanup(self.wait_reaped())

    async def run(
        self,
        fn: Callable[..., T],
        /,
        *args,
        timeout: float,
        cookie_opts=None,
        on_release: Callable[[], None] | None = None,
        **kwargs,
    ) -> T:
        release_callbacks: list[Callable[[], None]] = []
        if on_release is not None:
            release_callbacks.append(on_release)
        lease = self._limiter.try_acquire()
        if lease is None:
            for cb in release_callbacks:
                cb()
            raise ResourceBusy("服务繁忙，请稍后重试")
        release_callbacks.insert(0, lease.release)
        with self._idle_lock:
            generation = self._generation
        deadline = time.monotonic() + timeout
        holder: list[_WarmWorker | None] = [None]
        reusable = False
        handed_off = False
        try:
            worker, reused = await self._acquire_worker(deadline, generation, holder)
            request = (fn, args, kwargs, cookie_opts)
            try:
                await self._pipe_call(worker, worker.conn.send, deadline, request)
            except asyncio.TimeoutError:
                raise
            except (EOFError, OSError):
                if not reused:
                    raise
                self._schedule_reap(worker)
                holder[0] = None
                worker = await self._spawn_worker(deadline, generation, holder)
                await self._pipe_call(worker, worker.conn.send, deadline, request)

            msg = await self._receive(worker, deadline)
            kind = msg[0]
            if kind in ("result", "error"):
                reusable = not msg[2] and worker.is_usable()
                if kind == "result":
                    return msg[1]
                raise RuntimeError(str(msg[1]))
            raise RuntimeError(f"unexpected helper message: {kind!r}")
        finally:
            worker = holder[0]
            if worker is not None:
                if reusable:
                    with self._idle_lock:
                        if self._generation == generation and worker.is_usable():
                            self._idle.append(worker)
                            worker = None
                if worker is not None:
                    self._schedule_reap(worker, tuple(release_callbacks))
                    handed_off = True
            if not handed_off:
                for cb in release_callbacks:
                    try:
                        cb()
                    except BaseException:
                        pass


PARSE_ADMISSION = CapacityLimiter(MAX_PARSE_REQUESTS)
PREVIEW_ADMISSION = CapacityLimiter(MAX_PREVIEW_STREAMS)
DOWNLOAD_TRANSFER_ADMISSION = CapacityLimiter(MAX_DOWNLOAD_STREAMS)
PARSE_RATE = SlidingWindowRateLimiter(PARSE_REQUESTS_PER_MINUTE)
DOWNLOAD_RATE = SlidingWindowRateLimiter(DOWNLOAD_REQUESTS_PER_MINUTE)
DOWNLOAD_PREPARE_RATE = SlidingWindowRateLimiter(DOWNLOAD_REQUESTS_PER_MINUTE)
DOWNLOAD_MATERIALIZE_RATE = SlidingWindowRateLimiter(DOWNLOAD_REQUESTS_PER_MINUTE)
PREVIEW_RATE = SlidingWindowRateLimiter(PREVIEW_REQUESTS_PER_MINUTE)
EXTRACT_PROCESS_WORK = ProcessWork(MAX_EXTRACT_WORKERS)
DOWNLOAD_PROCESS_WORK = ProcessWork(MAX_DOWNLOAD_WORKERS)
BROWSER_ADMISSION = CapacityLimiter(1)
