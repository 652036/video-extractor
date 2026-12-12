"""Process-wide admission controls for expensive API work."""

from __future__ import annotations

import asyncio
from collections import deque
import multiprocessing
import os
import signal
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


def _process_entry(send, fn, args: tuple, kwargs: dict, cookie_opts) -> None:
    """Run one helper in a fresh process group and return a small pickled result."""
    try:
        if os.name != "nt":
            os.setsid()
        send.send(("ready", None))
        if cookie_opts is None:
            result = fn(*args, **kwargs)
        else:
            from .cookies import cookie_scope

            with cookie_scope(cookie_opts):
                result = fn(*args, **kwargs)
        send.send(("result", result))
    except BaseException as exc:
        try:
            from .redaction import redact_text

            safe_msg = redact_text(str(exc), max_len=240)
            payload = f"{type(exc).__name__}: {safe_msg}" if safe_msg else type(exc).__name__
            send.send(("error", payload))
        except BaseException:
            pass
    finally:
        send.close()


class ProcessWork:
    """Non-queueing killable workers for browser, subprocess, and transfer jobs."""

    def __init__(self, capacity: int) -> None:
        self._limiter = CapacityLimiter(capacity)
        self._context = multiprocessing.get_context("spawn")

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
        receive, send = self._context.Pipe(duplex=False)
        process = self._context.Process(
            target=_process_entry,
            args=(send, fn, args, kwargs, cookie_opts),
            daemon=False,
        )
        ready = False
        pipe_closed = False
        result_received = False
        result = None
        try:
            try:
                process.start()
            except BaseException:
                receive.close()
                send.close()
                raise
            send.close()
            deadline = time.monotonic() + timeout
            while True:
                # Observe exit before draining so a just-sent result is not skipped.
                exitcode = process.exitcode
                while not pipe_closed and receive.poll():
                    try:
                        kind, payload = receive.recv()
                    except EOFError:
                        # EOF is readable too; retain any result already received.
                        pipe_closed = True
                        break
                    if kind == "ready":
                        ready = True
                    elif kind == "result":
                        result_received = True
                        result = payload
                    elif kind == "error":
                        raise RuntimeError(str(payload))
                if exitcode is not None:
                    process.join()
                    if not result_received:
                        raise RuntimeError(f"helper exited without a result ({exitcode})")
                if result_received:
                    # The callable has completed even if its non-daemon threads
                    # are still holding the helper alive. Return its full result;
                    # finally terminates remaining work before releasing the slot.
                    return result
                if time.monotonic() >= deadline:
                    raise asyncio.TimeoutError
                await asyncio.sleep(0.02)
        finally:
            try:
                if process.pid is not None and process.is_alive():
                    await _terminate_process(process, ready)
            finally:
                receive.close()
                lease.release()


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

    deadline = time.monotonic() + 0.5
    while process.is_alive() and time.monotonic() < deadline:
        await asyncio.sleep(0.02)
    if process.is_alive():
        if os.name != "nt" and group_ready:
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
        else:
            process.kill()
    process.join(timeout=0.1)


PARSE_ADMISSION = CapacityLimiter(MAX_PARSE_REQUESTS)
PREVIEW_ADMISSION = CapacityLimiter(MAX_PREVIEW_STREAMS)
DOWNLOAD_TRANSFER_ADMISSION = CapacityLimiter(MAX_DOWNLOAD_STREAMS)
PARSE_RATE = SlidingWindowRateLimiter(PARSE_REQUESTS_PER_MINUTE)
DOWNLOAD_RATE = SlidingWindowRateLimiter(DOWNLOAD_REQUESTS_PER_MINUTE)
PREVIEW_RATE = SlidingWindowRateLimiter(PREVIEW_REQUESTS_PER_MINUTE)
EXTRACT_PROCESS_WORK = ProcessWork(MAX_EXTRACT_WORKERS)
DOWNLOAD_PROCESS_WORK = ProcessWork(MAX_DOWNLOAD_WORKERS)
BROWSER_ADMISSION = CapacityLimiter(1)
