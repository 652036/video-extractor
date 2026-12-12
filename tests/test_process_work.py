"""Regression coverage for the helper process result/EOF protocol."""

from __future__ import annotations

import asyncio
from collections import deque
import multiprocessing
import os
from pathlib import Path
import subprocess
import sys
import threading
import time
from types import SimpleNamespace

from fastapi.testclient import TestClient
import pytest

from app.cookies import CookieOpts, current as current_cookies
from app.extract import _expand_share
from app.jobs import STORE
from app.main import app as fastapi_app
from app.resources import ProcessWork


def _return_value(value):
    return value


def _worker_pid():
    return os.getpid()


def _current_cookiefile():
    return current_cookies().cookiefile


def _raise_error():
    raise ValueError("synthetic helper failure")


def _exit_without_result(exit_code):
    os._exit(exit_code)


def _sleep_until_cancelled():
    time.sleep(30)


def _spawn_grandchild_and_sleep(pid_file: str):
    proc = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(30)"])
    Path(pid_file).write_text(str(proc.pid), encoding="utf-8")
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

    async def run_and_close():
        try:
            return await worker.run(_return_value, value, timeout=10)
        finally:
            await worker.close()

    assert asyncio.run(run_and_close()) == value
    assert worker._limiter.active == 0


def test_spawn_propagates_helper_error_and_releases_slot():
    worker = ProcessWork(1)

    async def run_and_close():
        try:
            await worker.run(_raise_error, timeout=10)
        finally:
            await worker.close()

    with pytest.raises(RuntimeError, match="ValueError: synthetic helper failure"):
        asyncio.run(run_and_close())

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


def test_warm_pool_reuses_worker_and_close_shuts_down_idle_workers():
    worker = ProcessWork(1)
    existing_children = {child.pid for child in multiprocessing.active_children()}

    async def scenario():
        pid1 = await worker.run(_worker_pid, timeout=10)
        pid2 = await worker.run(_worker_pid, timeout=10)
        assert pid1 == pid2
        assert pid1 != os.getpid()
        assert len(worker._idle) == 1

        await worker.close()
        assert len(worker._idle) == 0
        assert {child.pid for child in multiprocessing.active_children()} <= existing_children

        # Pool remains usable after close() by lazily spawning a fresh worker.
        pid3 = await worker.run(_worker_pid, timeout=10)
        assert pid3 != pid1
        await worker.close()

    asyncio.run(scenario())
    assert worker._limiter.active == 0
    assert {child.pid for child in multiprocessing.active_children()} <= existing_children


def test_dirty_worker_is_recycled_and_next_call_gets_fresh_pid():
    worker = ProcessWork(1)
    existing_children = {child.pid for child in multiprocessing.active_children()}

    async def scenario():
        try:
            pid1 = await worker.run(_worker_pid, timeout=10)
            result = await worker.run(_return_with_lingering_thread, timeout=5)
            assert result == {"ok": True, "worker_pid": pid1}
            assert len(worker._idle) == 0
            assert {child.pid for child in multiprocessing.active_children()} <= existing_children

            pid2 = await worker.run(_worker_pid, timeout=10)
            assert pid2 != pid1
        finally:
            await worker.close()

    asyncio.run(scenario())
    assert worker._limiter.active == 0
    assert {child.pid for child in multiprocessing.active_children()} <= existing_children


def test_warm_worker_isolates_cookie_scope_across_calls(tmp_path):
    cookie_file = tmp_path / "cookies.txt"
    cookie_file.write_text("# Netscape HTTP Cookie File\n", encoding="utf-8")
    worker = ProcessWork(1)

    async def scenario():
        try:
            first = await worker.run(
                _current_cookiefile,
                timeout=10,
                cookie_opts=CookieOpts(cookiefile=str(cookie_file)),
            )
            second = await worker.run(_current_cookiefile, timeout=10)
            assert first == str(cookie_file)
            assert second is None
        finally:
            await worker.close()

    asyncio.run(scenario())


@pytest.mark.skipif(os.name == "nt", reason="POSIX process-group killpg verification")
def test_timeout_hard_kills_process_group_and_releases_slot(tmp_path):
    pid_file = tmp_path / "grandchild.pid"
    worker = ProcessWork(1)
    existing_children = {child.pid for child in multiprocessing.active_children()}

    async def scenario():
        # Warm up first so the timeout budget is spent inside the task, not interpreter startup.
        await worker.run(_worker_pid, timeout=10)
        with pytest.raises(asyncio.TimeoutError):
            await worker.run(_spawn_grandchild_and_sleep, str(pid_file), timeout=0.6)

    asyncio.run(scenario())

    assert worker._limiter.active == 0
    assert len(worker._idle) == 0
    assert {child.pid for child in multiprocessing.active_children()} <= existing_children
    if pid_file.is_file():
        grandchild_pid = int(pid_file.read_text(encoding="utf-8").strip())
        deadline = time.monotonic() + 1.0
        while time.monotonic() < deadline:
            try:
                os.kill(grandchild_pid, 0)
            except ProcessLookupError:
                break
            time.sleep(0.02)
        with pytest.raises(ProcessLookupError):
            os.kill(grandchild_pid, 0)


class _ScriptedContext:
    """Control exit/pipe ordering that OS scheduling otherwise makes intermittent."""

    def __init__(self, *, exit_after_poll=False, dirty=False):
        self.messages = deque([("ready", None), ("result", {"ok": True}, dirty)])
        self.exit_after_poll = exit_after_poll
        self.closed = False
        self.joined = False
        self.sent = []
        self.process = SimpleNamespace(
            pid=None,
            exitcode=None if exit_after_poll else 0,
            start=lambda: None,
            join=self.join,
            is_alive=lambda: self.process.exitcode is None,
        )

    def Pipe(self, *, duplex):
        assert duplex is True
        return self, SimpleNamespace(close=lambda: None)

    def Process(self, **kwargs):
        return self.process

    def send(self, payload):
        self.sent.append(payload)

    def poll(self, timeout=0.0):
        if self.exit_after_poll and len(self.messages) == 1:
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

    def join(self, timeout=None):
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
    context = _ScriptedContext(dirty=True)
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

    assert asyncio.run(worker.run(_return_value, timeout=0.5)) == {"ok": True}

    assert terminated == [123]
    assert not context.joined
    assert context.closed
    assert worker._limiter.active == 0


def test_expand_share_bypasses_worker_for_non_share_urls(monkeypatch):
    dispatched = []

    async def fake_run(fn, *args, **kwargs):
        dispatched.append((fn, args, kwargs))
        return "https://www.douyin.com/video/7654321"

    monkeypatch.setattr("app.extract.EXTRACT_PROCESS_WORK.run", fake_run)

    async def scenario():
        plain = await _expand_share("https://www.douyin.com/video/123456")
        bili = await _expand_share("https://player.bilibili.com/player.html?bvid=BV1xx411c7mD&p=2")
        xianyu = await _expand_share("https://h5.m.goofish.com/item?id=998877")
        assert plain == "https://www.douyin.com/video/123456"
        assert bili == "https://www.bilibili.com/video/BV1xx411c7mD?p=2"
        assert xianyu == "https://www.goofish.com/item?id=998877"
        assert dispatched == []

        share = await _expand_share("https://v.douyin.com/abc123/")
        assert share == "https://www.douyin.com/video/7654321"
        assert len(dispatched) == 1

    asyncio.run(scenario())


def test_download_bypasses_worker_for_cached_file_and_falls_back_when_missing(tmp_path, monkeypatch):
    cached = tmp_path / "sample.mp4"
    payload = b"\x00\x00\x00\x18ftypisom0123456789abcdef"
    cached.write_bytes(payload)

    job = STORE.create(
        page_url="https://www.douyin.com/video/123456",
        title="cached_sample",
        ext="mp4",
        filesize=len(payload),
        thumbnail=None,
        extractor="share-page",
        platform="douyin",
        direct_url="https://cdn.example/video.mp4",
        needs_merge=False,
    )
    STORE.set_path(job.id, cached)

    calls = []

    async def fake_download_run(fn, *args, **kwargs):
        calls.append((fn, args, kwargs))
        cached.write_bytes(payload)
        return cached

    monkeypatch.setattr("app.main.DOWNLOAD_PROCESS_WORK.run", fake_download_run)
    monkeypatch.setattr("app.main.DOWNLOAD_RATE.allow", lambda *_args, **_kwargs: True)

    with TestClient(fastapi_app) as client:
        full_resp = client.get(f"/api/download?job={job.id}")
        assert full_resp.status_code == 200
        assert full_resp.content == payload
        assert calls == []

        range_resp = client.get(f"/api/download?job={job.id}", headers={"Range": "bytes=0-7"})
        assert range_resp.status_code == 206
        assert range_resp.content == payload[:8]
        assert range_resp.headers["content-range"] == f"bytes 0-7/{len(payload)}"
        assert calls == []

        # If the cached file disappears (e.g., concurrent cleanup), fall back to worker dispatch.
        cached.unlink()
        fallback_resp = client.get(f"/api/download?job={job.id}")
        assert fallback_resp.status_code == 200
        assert fallback_resp.content == payload
        assert len(calls) == 1
