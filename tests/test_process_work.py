"""Regression coverage for the helper process result/EOF protocol."""

from __future__ import annotations

import asyncio
from collections import deque
import multiprocessing
import os
import threading
import time
from types import SimpleNamespace

import pytest

from app.resources import ProcessWork


def _return_value(value):
    return value


def _raise_error():
    raise ValueError("synthetic helper failure")


def _exit_without_result(exit_code):
    os._exit(exit_code)


def _sleep_until_cancelled():
    time.sleep(30)


def _return_with_lingering_thread():
    started = threading.Event()

    def slow_peer():
        started.set()
        time.sleep(30)

    threading.Thread(target=slow_peer, daemon=False).start()
    if not started.wait(1):
        raise RuntimeError("synthetic slow peer did not start")
    return {"ok": True, "worker_pid": os.getpid()}


@pytest.mark.parametrize("value", [{"ok": True}, None, False])
def test_spawn_preserves_result_after_ready_and_pipe_close(value):
    worker = ProcessWork(1)

    assert asyncio.run(worker.run(_return_value, value, timeout=10)) == value
    assert worker._limiter.active == 0


def test_spawn_propagates_helper_error_and_releases_slot():
    worker = ProcessWork(1)

    with pytest.raises(RuntimeError, match="ValueError: synthetic helper failure"):
        asyncio.run(worker.run(_raise_error, timeout=10))

    assert worker._limiter.active == 0


@pytest.mark.parametrize("exit_code", [0, 7])
def test_spawn_without_result_reports_exit_code_and_releases_slot(exit_code):
    worker = ProcessWork(1)

    with pytest.raises(RuntimeError, match=rf"helper exited without a result \({exit_code}\)"):
        asyncio.run(worker.run(_exit_without_result, exit_code, timeout=10))

    assert worker._limiter.active == 0


def test_cancellation_terminates_child_and_releases_slot():
    worker = ProcessWork(1)
    existing_children = {child.pid for child in multiprocessing.active_children()}

    async def cancel_running_worker():
        task = asyncio.create_task(worker.run(_sleep_until_cancelled, timeout=10))
        await asyncio.sleep(0)
        assert worker._limiter.active == 1
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task

    asyncio.run(cancel_running_worker())

    assert worker._limiter.active == 0
    assert {child.pid for child in multiprocessing.active_children()} <= existing_children


def test_spawn_returns_result_and_cleans_up_lingering_non_daemon_thread():
    worker = ProcessWork(1)
    existing_children = {child.pid for child in multiprocessing.active_children()}

    result = asyncio.run(worker.run(_return_with_lingering_thread, timeout=5))

    assert result["ok"] is True
    assert result["worker_pid"] != os.getpid()
    assert worker._limiter.active == 0
    assert {child.pid for child in multiprocessing.active_children()} <= existing_children


class _ScriptedContext:
    """Control exit/pipe ordering that OS scheduling otherwise makes intermittent."""

    def __init__(self, *, exit_after_poll=False):
        self.messages = deque([("ready", None), ("result", {"ok": True})])
        self.exit_after_poll = exit_after_poll
        self.closed = False
        self.joined = False
        self.process = SimpleNamespace(
            pid=None,
            exitcode=None if exit_after_poll else 0,
            start=lambda: None,
            join=self.join,
        )

    def Pipe(self, *, duplex):
        assert duplex is False
        return self, SimpleNamespace(close=lambda: None)

    def Process(self, **kwargs):
        return self.process

    def poll(self):
        if self.exit_after_poll:
            # The child sends its result and exits just after poll saw no data.
            self.exit_after_poll = False
            self.process.exitcode = 0
            return False
        return True  # Data and EOF both make a real Connection readable.

    def recv(self):
        if self.messages:
            return self.messages.popleft()
        raise EOFError

    def close(self):
        self.closed = True

    def join(self):
        self.joined = True


@pytest.mark.parametrize("exit_after_poll", [False, True])
def test_result_survives_eof_and_exit_poll_race(exit_after_poll):
    worker = ProcessWork(1)
    context = _ScriptedContext(exit_after_poll=exit_after_poll)
    worker._context = context

    assert asyncio.run(worker.run(_return_value, timeout=1)) == {"ok": True}
    assert context.joined
    assert context.closed
    assert worker._limiter.active == 0


def test_result_and_eof_return_after_terminating_a_still_running_helper(monkeypatch):
    worker = ProcessWork(1)
    context = _ScriptedContext()
    context.process.exitcode = None
    context.process.pid = 123
    context.process.is_alive = lambda: True
    worker._context = context
    terminated = []

    async def terminate(process, group_ready):
        assert process is context.process
        assert group_ready is True
        assert worker._limiter.active == 1
        assert not context.closed
        terminated.append(process.pid)

    monkeypatch.setattr("app.resources._terminate_process", terminate)

    assert asyncio.run(worker.run(_return_value, timeout=0.02)) == {"ok": True}

    assert terminated == [123]
    assert not context.joined
    assert context.closed
    assert worker._limiter.active == 0
