"""Regression coverage for the helper process result/EOF protocol."""

from __future__ import annotations

import asyncio
from collections import deque
import multiprocessing
import os
import signal
import socket
from pathlib import Path
import subprocess
import sys
import threading
import time
from types import SimpleNamespace

from fastapi.testclient import TestClient
import pytest

from app.cookies import CookieOpts, current as current_cookies
from app.egress_proxy import get_egress_proxy, known_background_threads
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
    code = (
        "import os, signal, sys, time; "
        "from pathlib import Path; "
        "signal.signal(signal.SIGTERM, signal.SIG_IGN); "
        "Path(sys.argv[1]).write_text(str(os.getpid()), encoding='utf-8'); "
        "time.sleep(30)"
    )
    proc = subprocess.Popen([sys.executable, "-c", code, pid_file])
    try:
        proc.wait()
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait()


def _return_with_lingering_thread():
    started = threading.Event()

    def slow_peer():
        started.set()
        time.sleep(30)

    threading.Thread(target=slow_peer, daemon=False).start()
    if not started.wait(1):
        raise RuntimeError("synthetic slow peer did not start")
    return {"ok": True, "worker_pid": os.getpid()}


_LINGERING_PROXY_SOCKETS: list[socket.socket] = []


def _egress_proxy_worker_pid():
    proxy = get_egress_proxy()
    return os.getpid(), proxy.port


def _egress_proxy_with_extra_thread(thread_name: str):
    get_egress_proxy()
    started = threading.Event()

    def slow_peer():
        started.set()
        time.sleep(30)

    threading.Thread(target=slow_peer, name=thread_name, daemon=True).start()
    if not started.wait(1):
        raise RuntimeError("synthetic lingering thread did not start")
    return os.getpid()


def _egress_proxy_with_lingering_client_thread():
    proxy = get_egress_proxy()
    sock = socket.create_connection((proxy.host, proxy.port), timeout=2)
    sock.sendall(b"GET http://example.com/ HTTP/1.1\r\n")
    _LINGERING_PROXY_SOCKETS.append(sock)
    deadline = time.monotonic() + 1.0
    while threading.active_count() < 3 and time.monotonic() < deadline:
        time.sleep(0.01)
    if threading.active_count() < 3:
        raise RuntimeError("egress proxy did not spawn client handler thread")
    return os.getpid()


def _egress_proxy_clean_connect(upstream_port: int):
    import base64
    from app import egress_proxy

    proxy = get_egress_proxy()
    orig_validate = egress_proxy.validate_and_resolve_url
    orig_connect = egress_proxy._connect_pinned_ip
    egress_proxy.validate_and_resolve_url = lambda url, require_resolution=True: ["93.184.216.34"]
    egress_proxy._connect_pinned_ip = lambda ips, port, timeout: socket.create_connection(
        ("127.0.0.1", upstream_port), timeout=timeout
    )
    try:
        tok = base64.b64encode(f"{proxy.username}:{proxy.password}".encode("utf-8")).decode("ascii")
        with socket.create_connection((proxy.host, proxy.port), timeout=5.0) as sock:
            sock.settimeout(5.0)
            sock.sendall(
                (
                    "CONNECT public.example:443 HTTP/1.1\r\n"
                    "Host: public.example:443\r\n"
                    f"Proxy-Authorization: Basic {tok}\r\n\r\n"
                ).encode("ascii")
            )
            buf = bytearray()
            while b"\r\n\r\n" not in buf:
                chunk = sock.recv(4096)
                if not chunk:
                    raise RuntimeError("proxy closed before CONNECT 200")
                buf.extend(chunk)
            if not bytes(buf).startswith(b"HTTP/1.1 200 "):
                raise RuntimeError(f"unexpected CONNECT response: {bytes(buf[:64])!r}")
            sock.sendall(b"PING")
            reply = bytearray()
            while len(reply) < 4:
                chunk = sock.recv(4096)
                if not chunk:
                    break
                reply.extend(chunk)
        return os.getpid(), proxy.port, bytes(reply)
    finally:
        egress_proxy.validate_and_resolve_url = orig_validate
        egress_proxy._connect_pinned_ip = orig_connect


def _egress_proxy_clean_http(upstream_port: int):
    import base64
    from app import egress_proxy

    proxy = get_egress_proxy()
    orig_validate = egress_proxy.validate_and_resolve_url
    orig_connect = egress_proxy._connect_pinned_ip
    egress_proxy.validate_and_resolve_url = lambda url, require_resolution=True: ["93.184.216.34"]
    egress_proxy._connect_pinned_ip = lambda ips, port, timeout: socket.create_connection(
        ("127.0.0.1", upstream_port), timeout=timeout
    )
    try:
        tok = base64.b64encode(f"{proxy.username}:{proxy.password}".encode("utf-8")).decode("ascii")
        with socket.create_connection((proxy.host, proxy.port), timeout=5.0) as sock:
            sock.settimeout(5.0)
            sock.sendall(
                (
                    "GET http://public.example/ping HTTP/1.1\r\n"
                    "Host: public.example\r\n"
                    f"Proxy-Authorization: Basic {tok}\r\n\r\n"
                ).encode("ascii")
            )
            chunks = []
            while True:
                chunk = sock.recv(4096)
                if not chunk:
                    break
                chunks.append(chunk)
        return os.getpid(), proxy.port, b"".join(chunks)
    finally:
        egress_proxy.validate_and_resolve_url = orig_validate
        egress_proxy._connect_pinned_ip = orig_connect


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

    async def scenario():
        with pytest.raises(RuntimeError, match=rf"helper exited without a result \({exit_code}\)"):
            await worker.run(_exit_without_result, exit_code, timeout=10)
        await worker.wait_reaped()

    asyncio.run(scenario())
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
        await worker.wait_reaped()

    asyncio.run(cancel_running_worker())

    assert worker._limiter.active == 0
    assert {child.pid for child in multiprocessing.active_children()} <= existing_children


def test_spawn_returns_result_and_cleans_up_lingering_non_daemon_thread():
    worker = ProcessWork(1)
    existing_children = {child.pid for child in multiprocessing.active_children()}

    async def scenario():
        result = await worker.run(_return_with_lingering_thread, timeout=5)
        await worker.wait_reaped()
        return result

    result = asyncio.run(scenario())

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
            await worker.wait_reaped()
            assert {child.pid for child in multiprocessing.active_children()} <= existing_children

            pid2 = await worker.run(_worker_pid, timeout=10)
            assert pid2 != pid1
        finally:
            await worker.close()

    asyncio.run(scenario())
    assert worker._limiter.active == 0
    assert {child.pid for child in multiprocessing.active_children()} <= existing_children


def test_warm_worker_reuses_pid_with_egress_proxy_and_avoids_resource_busy():
    worker = ProcessWork(1)
    existing_children = {child.pid for child in multiprocessing.active_children()}

    async def scenario():
        try:
            pid1, port1 = await worker.run(_egress_proxy_worker_pid, timeout=10)
            assert pid1 != os.getpid()
            assert len(worker._idle) == 1
            assert worker._limiter.active == 0

            # Immediate back-to-back calls must reuse the warm worker without ResourceBusy.
            pid2, port2 = await worker.run(_egress_proxy_worker_pid, timeout=10)
            assert (pid2, port2) == (pid1, port1)
            assert len(worker._idle) == 1
            assert worker._limiter.active == 0

            pid3, port3 = await worker.run(_egress_proxy_worker_pid, timeout=10)
            assert (pid3, port3) == (pid1, port1)
            assert len(worker._idle) == 1
        finally:
            await worker.close()

    asyncio.run(scenario())
    assert worker._limiter.active == 0
    assert {child.pid for child in multiprocessing.active_children()} <= existing_children


@pytest.mark.parametrize("thread_name", ["lingering-extra", "egress-proxy-fake"])
def test_egress_proxy_worker_with_lingering_or_fake_named_thread_is_reaped(thread_name):
    worker = ProcessWork(1)
    existing_children = {child.pid for child in multiprocessing.active_children()}

    async def scenario():
        try:
            pid1, _ = await worker.run(_egress_proxy_worker_pid, timeout=10)
            assert len(worker._idle) == 1

            dirty_pid = await worker.run(_egress_proxy_with_extra_thread, thread_name, timeout=10)
            assert dirty_pid == pid1
            assert len(worker._idle) == 0
            await worker.wait_reaped()
            assert {child.pid for child in multiprocessing.active_children()} <= existing_children

            pid2, _ = await worker.run(_egress_proxy_worker_pid, timeout=10)
            assert pid2 != pid1
            assert len(worker._idle) == 1
        finally:
            await worker.close()

    asyncio.run(scenario())
    assert worker._limiter.active == 0
    assert {child.pid for child in multiprocessing.active_children()} <= existing_children


def test_egress_proxy_worker_with_lingering_client_handler_is_reaped():
    worker = ProcessWork(1)
    existing_children = {child.pid for child in multiprocessing.active_children()}

    async def scenario():
        try:
            pid1, _ = await worker.run(_egress_proxy_worker_pid, timeout=10)
            assert len(worker._idle) == 1

            dirty_pid = await worker.run(_egress_proxy_with_lingering_client_thread, timeout=10)
            assert dirty_pid == pid1
            assert len(worker._idle) == 0
            await worker.wait_reaped()
            assert {child.pid for child in multiprocessing.active_children()} <= existing_children

            pid2, _ = await worker.run(_egress_proxy_worker_pid, timeout=10)
            assert pid2 != pid1
            assert len(worker._idle) == 1
        finally:
            await worker.close()

    asyncio.run(scenario())
    assert worker._limiter.active == 0
    assert {child.pid for child in multiprocessing.active_children()} <= existing_children


def test_known_background_threads_reflects_egress_proxy_lifecycle(monkeypatch):
    import app.egress_proxy as egress_proxy

    monkeypatch.setattr(egress_proxy, "_PROXY_SINGLETON", None)
    assert known_background_threads() == ()
    assert egress_proxy._PROXY_SINGLETON is None

    proxy = get_egress_proxy()
    try:
        assert known_background_threads() == (proxy._accept_thread,)
    finally:
        proxy.close()

    assert known_background_threads() == ()


@pytest.mark.parametrize("upstream_fin_delay", [0.0, 0.03], ids=["0ms-fin", "30ms-fin"])
def test_warm_worker_reuses_pid_across_clean_proxied_connect_requests(upstream_fin_delay):
    stop = threading.Event()
    upstream_srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    upstream_srv.bind(("127.0.0.1", 0))
    upstream_srv.listen(16)
    upstream_srv.settimeout(0.2)
    upstream_port = upstream_srv.getsockname()[1]

    def serve_connect_upstream():
        while not stop.is_set():
            try:
                conn, _ = upstream_srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            try:
                with conn:
                    conn.settimeout(2.0)
                    data = conn.recv(4096)
                    if data == b"PING":
                        conn.sendall(b"PONG")
                    if upstream_fin_delay > 0:
                        time.sleep(upstream_fin_delay)
            except OSError:
                pass

    server_thread = threading.Thread(target=serve_connect_upstream, daemon=True)
    server_thread.start()

    worker = ProcessWork(1)
    existing_children = {child.pid for child in multiprocessing.active_children()}

    async def scenario():
        try:
            seen: list[tuple[int, int]] = []
            for _ in range(5):
                pid, port, reply = await worker.run(_egress_proxy_clean_connect, upstream_port, timeout=10)
                assert reply == b"PONG"
                assert pid != os.getpid()
                assert len(worker._idle) == 1
                assert worker._limiter.active == 0
                seen.append((pid, port))
            assert len(set(seen)) == 1
        finally:
            await worker.close()

    try:
        asyncio.run(scenario())
    finally:
        stop.set()
        upstream_srv.close()
        server_thread.join(timeout=2.0)

    assert worker._limiter.active == 0
    assert {child.pid for child in multiprocessing.active_children()} <= existing_children


def test_warm_worker_reuses_pid_across_clean_proxied_http_requests():
    stop = threading.Event()
    upstream_srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    upstream_srv.bind(("127.0.0.1", 0))
    upstream_srv.listen(16)
    upstream_srv.settimeout(0.2)
    upstream_port = upstream_srv.getsockname()[1]

    def serve_http_upstream():
        while not stop.is_set():
            try:
                conn, _ = upstream_srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            try:
                with conn:
                    conn.settimeout(2.0)
                    buf = bytearray()
                    while b"\r\n\r\n" not in buf:
                        chunk = conn.recv(4096)
                        if not chunk:
                            break
                        buf.extend(chunk)
                    conn.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK")
            except OSError:
                pass

    server_thread = threading.Thread(target=serve_http_upstream, daemon=True)
    server_thread.start()

    worker = ProcessWork(1)
    existing_children = {child.pid for child in multiprocessing.active_children()}

    async def scenario():
        try:
            seen: list[tuple[int, int]] = []
            for _ in range(5):
                pid, port, resp = await worker.run(_egress_proxy_clean_http, upstream_port, timeout=10)
                assert resp.startswith(b"HTTP/1.1 200 OK\r\n")
                assert resp.endswith(b"\r\n\r\nOK")
                assert pid != os.getpid()
                assert len(worker._idle) == 1
                assert worker._limiter.active == 0
                seen.append((pid, port))
            assert len(set(seen)) == 1
        finally:
            await worker.close()

    try:
        asyncio.run(scenario())
    finally:
        stop.set()
        upstream_srv.close()
        server_thread.join(timeout=2.0)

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
        await worker.wait_reaped()

    asyncio.run(scenario())

    assert worker._limiter.active == 0
    assert len(worker._idle) == 0
    assert {child.pid for child in multiprocessing.active_children()} <= existing_children
    grandchild_pid = int(pid_file.read_text(encoding="utf-8"))
    deadline = time.monotonic() + 1.0
    while True:
        try:
            os.kill(grandchild_pid, 0)
        except ProcessLookupError:
            break
        # A container PID 1 may not reap an orphaned zombie. It cannot run or hold resources
        # from the request; a live child (including one ignoring SIGTERM) must fail the test.
        if sys.platform.startswith("linux"):
            try:
                state = Path(f"/proc/{grandchild_pid}/stat").read_text().rsplit(")", 1)[1].split()[0]
            except FileNotFoundError:
                break
            if state == "Z":
                break
        if time.monotonic() >= deadline:
            try:
                os.kill(grandchild_pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            pytest.fail("download worker left a live descendant")
        time.sleep(0.02)


class _ScriptedContext:
    """Control exit/pipe ordering that OS scheduling otherwise makes intermittent."""

    def __init__(self, *, exit_with_result=False, dirty=False):
        self.messages = deque([("ready", None), ("result", {"ok": True}, dirty)])
        self.exit_with_result = exit_with_result
        self.closed = False
        self.joined = False
        self.sent = []
        self.process = SimpleNamespace(
            pid=None,
            exitcode=None if exit_with_result else 0,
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

    def recv(self):
        if self.messages:
            if self.exit_with_result and len(self.messages) == 1:
                # The child can exit without the parent observing process liveness before the result.
                self.process.exitcode = 0
            return self.messages.popleft()
        raise EOFError

    def close(self):
        self.closed = True

    def join(self, timeout=None):
        self.joined = True


@pytest.mark.parametrize("exit_with_result", [False, True])
def test_result_survives_eof_and_process_exit(exit_with_result):
    worker = ProcessWork(1)
    context = _ScriptedContext(exit_with_result=exit_with_result)
    worker._context = context

    async def scenario():
        result = await worker.run(_return_value, timeout=1)
        await worker.wait_reaped()
        return result

    assert asyncio.run(scenario()) == {"ok": True}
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

    def terminate(process, group_ready):
        assert process is context.process
        assert group_ready is True
        assert worker._limiter.active == 1
        assert not context.closed
        terminated.append(process.pid)

    monkeypatch.setattr("app.resources._terminate_process_sync", terminate)

    async def scenario():
        result = await worker.run(_return_value, timeout=0.5)
        await worker.wait_reaped()
        return result

    assert asyncio.run(scenario()) == {"ok": True}

    assert terminated == [123]
    assert not context.joined
    assert context.closed
    assert worker._limiter.active == 0


@pytest.mark.parametrize("stop", ["timeout", "close", "cancel"])
def test_blocked_result_frame_remains_interruptible(monkeypatch, stop):
    worker = ProcessWork(1)
    entered_read = threading.Event()
    release_read = threading.Event()
    cleanup_started = threading.Event()
    finish_cleanup = threading.Event()

    class PartialResultContext(_ScriptedContext):
        def recv(self):
            if len(self.messages) == 1:
                entered_read.set()
                assert release_read.wait(3), "blocked result read was not interrupted by teardown"
                raise EOFError
            return super().recv()

    context = PartialResultContext()
    context.process.exitcode = None
    context.process.pid = 123
    worker._context = context

    def terminate(process, group_ready):
        assert process is context.process
        assert group_ready
        assert worker._limiter.active == 1
        if stop == "cancel":
            cleanup_started.set()
            assert finish_cleanup.wait(3), "test did not release background reaper"
        process.exitcode = -1
        release_read.set()

    monkeypatch.setattr("app.resources._terminate_process_sync", terminate)

    async def scenario():
        request = asyncio.create_task(worker.run(_return_value, timeout=0.4 if stop == "timeout" else 5))
        assert await asyncio.to_thread(entered_read.wait, 1), "worker did not begin reading the partial frame"
        if stop == "close":
            await worker.close()
            with pytest.raises(RuntimeError, match="helper exited without a result"):
                await request
            await worker.wait_reaped()
        elif stop == "cancel":
            request.cancel()
            with pytest.raises(asyncio.CancelledError):
                await request
            assert await asyncio.to_thread(cleanup_started.wait, 1), "background reaper did not start"
            assert worker._limiter.active == 1
            finish_cleanup.set()
            await worker.wait_reaped()
        else:
            with pytest.raises(asyncio.TimeoutError):
                await request
            await worker.wait_reaped()

    asyncio.run(scenario())
    assert context.closed
    assert not worker._idle
    assert not worker._workers
    assert worker._limiter.active == 0


def test_idle_pool_is_reaped_before_interpreter_waits_for_children(tmp_path):
    script = tmp_path / "pool_exit.py"
    script.write_text(
        "import asyncio, os\n"
        "from app.resources import ProcessWork\n"
        "if __name__ == '__main__':\n"
        "    pool = ProcessWork(1)\n"
        "    print(asyncio.run(pool.run(os.getpid, timeout=8)), flush=True)\n",
        encoding="utf-8",
    )
    env = os.environ.copy()
    env["PYTHONPATH"] = str(Path(__file__).resolve().parent.parent)
    result = subprocess.run(
        [sys.executable, str(script)],
        env=env,
        timeout=12,
        check=True,
        capture_output=True,
        text=True,
    )
    assert int(result.stdout.strip()) != os.getpid()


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


@pytest.mark.parametrize("cancel", [True, False], ids=["cancelled", "timed-out"])
def test_queued_worker_start_does_not_leak_capacity(cancel):
    """With no free executor threads, even a queued spawn must release its lease."""
    from concurrent.futures import ThreadPoolExecutor

    async def exercise():
        pool = ProcessWork(1)
        loop = asyncio.get_running_loop()
        default = ThreadPoolExecutor(max_workers=1)
        loop.set_default_executor(default)
        gate = threading.Event()
        # Saturate the loop's executor and the pool's I/O thread before submitting.
        blockers = [executor.submit(gate.wait, 5) for executor in (default, pool._io_executor)]
        job = asyncio.create_task(pool.run(_return_value, 1, timeout=1 if cancel else 0.05))
        try:
            await asyncio.sleep(0)
            assert pool._limiter.active == 1
            if cancel:
                job.cancel()
            with pytest.raises(asyncio.CancelledError if cancel else asyncio.TimeoutError):
                await asyncio.wait_for(asyncio.shield(job), 0.8)
            assert job.done(), "timeout must include time queued to start"
            await asyncio.wait_for(pool.wait_reaped(), 0.8)
            assert pool._limiter.active == 0
            assert not pool._workers
        finally:
            gate.set()
            if not job.done():
                job.cancel()
            await asyncio.gather(job, return_exceptions=True)
            for task in blockers:
                task.result(timeout=1)
            # Unblock a stuck reaper on pre-fix code so a regression cannot hang pytest.
            with pool._idle_lock:
                for worker in pool._workers:
                    if worker.start_done is not None:
                        worker.start_done.set()
            await pool.close()

    asyncio.run(exercise())
