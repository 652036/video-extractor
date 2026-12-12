"""Local file streaming off-loop I/O, Range handling, cleanup, and responsiveness tests."""

from __future__ import annotations

import asyncio
from pathlib import Path
import threading
import time
from types import SimpleNamespace

import pytest
from fastapi import HTTPException, Request

from app import main, preview
from app.jobs import JobStore
from app.resources import CapacityLimiter, SlidingWindowRateLimiter


def _make_request(path: str, method: str = "GET", range_header: str | None = None, *, asgi_version: str = "2.4") -> Request:
    headers = [] if range_header is None else [(b"range", range_header.encode())]
    return Request({
        "type": "http",
        "method": method,
        "scheme": "http",
        "path": path,
        "query_string": b"",
        "client": ("127.0.0.1", 12345),
        "headers": headers,
        "asgi": {"version": "3.0", "spec_version": asgi_version},
    })


async def _consume(response) -> bytes:
    chunks = [chunk async for chunk in response.body_iterator]
    if response.background is not None:
        await response.background()
    return b"".join(chunks)


@pytest.fixture
def local_harness(monkeypatch, tmp_path):
    store = JobStore(download_dir=tmp_path, cookie_upload_dir=tmp_path)
    preview_limiter = CapacityLimiter(4)
    download_limiter = CapacityLimiter(4)

    monkeypatch.setattr(preview, "STORE", store)
    monkeypatch.setattr(preview, "PREVIEW_ADMISSION", preview_limiter)
    monkeypatch.setattr(preview, "PREVIEW_RATE", SlidingWindowRateLimiter(1000))
    monkeypatch.setattr(preview, "_ACTIVE_PREVIEWS", set())

    monkeypatch.setattr(main, "STORE", store)
    monkeypatch.setattr(main, "DOWNLOAD_TRANSFER_ADMISSION", download_limiter)
    monkeypatch.setattr(main, "DOWNLOAD_RATE", SlidingWindowRateLimiter(1000))

    async def fake_run(fn, /, item, **kwargs):
        return item.filepath

    monkeypatch.setattr(main.DOWNLOAD_PROCESS_WORK, "run", fake_run)

    def make_file(name: str, data: bytes) -> Path:
        path = tmp_path / name
        path.write_bytes(data)
        return path

    def make_job(filepath: Path | None = None, *, ext: str = "mp4", direct_url: str | None = None):
        item = store.create(
            page_url="https://www.douyin.com/video/7321000000000000001",
            title="Local Video",
            ext=ext,
            filesize=filepath.stat().st_size if filepath and filepath.is_file() else None,
            thumbnail=None,
            extractor="share-page",
            platform="Douyin",
            direct_url=direct_url,
            extra={},
        )
        if filepath is not None:
            store.set_path(item.id, filepath)
        return item

    yield SimpleNamespace(
        store=store,
        tmp_path=tmp_path,
        preview_limiter=preview_limiter,
        download_limiter=download_limiter,
        make_file=make_file,
        make_job=make_job,
    )
    asyncio.run(preview.close_client())


# ---------------------------------------------------------------------------
# /api/download tests
# ---------------------------------------------------------------------------


def test_download_full_and_partial_ranges(local_harness):
    payload = bytes(i % 256 for i in range(150_000))
    video = local_harness.make_file("sample.mp4", payload)
    item = local_harness.make_job(video)

    async def scenario():
        # Full 200 download (multi-chunk > 64 KiB)
        resp = await main.download(_make_request("/api/download"), item.id)
        assert resp.status_code == 200
        assert resp.headers["accept-ranges"] == "bytes"
        assert resp.headers["content-length"] == str(len(payload))
        assert "content-range" not in resp.headers
        assert "attachment;" in resp.headers["content-disposition"]
        assert resp.media_type == "video/mp4"
        assert local_harness.download_limiter.active == 1
        assert await _consume(resp) == payload
        assert local_harness.download_limiter.active == 0

        # Explicit 206 Range
        resp = await main.download(_make_request("/api/download", range_header="bytes=100-999"), item.id)
        assert resp.status_code == 206
        assert resp.headers["content-range"] == f"bytes 100-999/{len(payload)}"
        assert resp.headers["content-length"] == "900"
        assert await _consume(resp) == payload[100:1000]
        assert local_harness.download_limiter.active == 0

        # Suffix Range
        resp = await main.download(_make_request("/api/download", range_header="bytes=-64"), item.id)
        assert resp.status_code == 206
        assert resp.headers["content-range"] == f"bytes {len(payload) - 64}-{len(payload) - 1}/{len(payload)}"
        assert resp.headers["content-length"] == "64"
        assert await _consume(resp) == payload[-64:]
        assert local_harness.download_limiter.active == 0

        # Open-ended Range
        resp = await main.download(_make_request("/api/download", range_header="bytes=149900-"), item.id)
        assert resp.status_code == 206
        assert resp.headers["content-range"] == f"bytes 149900-{len(payload) - 1}/{len(payload)}"
        assert resp.headers["content-length"] == "100"
        assert await _consume(resp) == payload[149900:]
        assert local_harness.download_limiter.active == 0

    asyncio.run(scenario())


@pytest.mark.parametrize("bad_range", ["bytes=999999-", "bytes=50-10", "bytes=0-1,2-3", "items=0-10"])
def test_download_invalid_range_returns_416_and_releases_lease(local_harness, bad_range):
    video = local_harness.make_file("sample.mp4", b"x" * 1024)
    item = local_harness.make_job(video)

    async def scenario():
        with pytest.raises(HTTPException) as exc:
            await main.download(_make_request("/api/download", range_header=bad_range), item.id)
        assert exc.value.status_code == 416
        assert local_harness.download_limiter.active == 0

    asyncio.run(scenario())


# ---------------------------------------------------------------------------
# /api/preview local file tests
# ---------------------------------------------------------------------------


def test_preview_local_full_partial_and_head(local_harness):
    payload = bytes((i * 7) % 256 for i in range(140_000))
    video = local_harness.make_file("preview.mp4", payload)
    item = local_harness.make_job(video)

    async def scenario():
        # Full GET 200
        resp = await preview.preview(_make_request("/api/preview"), item.id)
        assert resp.status_code == 200
        assert resp.headers["accept-ranges"] == "bytes"
        assert resp.headers["content-disposition"] == "inline"
        assert resp.headers["cache-control"] == "no-store"
        assert resp.headers["content-length"] == str(len(payload))
        assert "content-range" not in resp.headers
        assert local_harness.preview_limiter.active == 1
        assert await _consume(resp) == payload
        assert local_harness.preview_limiter.active == 0

        # Partial GET 206
        resp = await preview.preview(_make_request("/api/preview", range_header="bytes=10-109"), item.id)
        assert resp.status_code == 206
        assert resp.headers["content-range"] == f"bytes 10-109/{len(payload)}"
        assert resp.headers["content-length"] == "100"
        assert await _consume(resp) == payload[10:110]
        assert local_harness.preview_limiter.active == 0

        # Suffix GET 206
        resp = await preview.preview(_make_request("/api/preview", range_header="bytes=-32"), item.id)
        assert resp.status_code == 206
        assert resp.headers["content-range"] == f"bytes {len(payload) - 32}-{len(payload) - 1}/{len(payload)}"
        assert await _consume(resp) == payload[-32:]
        assert local_harness.preview_limiter.active == 0

        # HEAD without Range
        resp = await preview.preview(_make_request("/api/preview", method="HEAD"), item.id)
        assert resp.status_code == 200
        assert resp.headers["content-length"] == str(len(payload))
        assert "content-range" not in resp.headers
        assert resp.headers["cache-control"] == "no-store"
        assert local_harness.preview_limiter.active == 0

        # HEAD with Range
        resp = await preview.preview(_make_request("/api/preview", method="HEAD", range_header="bytes=0-99"), item.id)
        assert resp.status_code == 206
        assert resp.headers["content-range"] == f"bytes 0-99/{len(payload)}"
        assert resp.headers["content-length"] == "100"
        assert local_harness.preview_limiter.active == 0

    asyncio.run(scenario())


@pytest.mark.parametrize("bad_range", ["bytes=5000-", "bytes=20-5", "bytes=0-1,2-3"])
def test_preview_local_invalid_range_returns_416_and_releases_lease(local_harness, bad_range):
    video = local_harness.make_file("preview.mp4", b"y" * 512)
    item = local_harness.make_job(video)

    async def scenario():
        with pytest.raises(HTTPException) as exc:
            await preview.preview(_make_request("/api/preview", range_header=bad_range), item.id)
        assert exc.value.status_code == 416
        assert local_harness.preview_limiter.active == 0

    asyncio.run(scenario())


@pytest.mark.parametrize("kind", ["missing", "empty", "directory"])
def test_preview_probe_handles_missing_empty_or_non_regular_files(local_harness, kind):
    if kind == "missing":
        target = local_harness.tmp_path / "does_not_exist.mp4"
    elif kind == "empty":
        target = local_harness.make_file("empty.mp4", b"")
    else:
        target = local_harness.tmp_path / "subdir"
        target.mkdir()

    item = local_harness.make_job(target, direct_url=None)

    async def scenario():
        # Falls through cleanly to unsupported (415) since direct_url is None, without raising OSError.
        resp = await preview.preview(_make_request("/api/preview"), item.id)
        assert resp.status_code == 415
        assert local_harness.preview_limiter.active == 0

    asyncio.run(scenario())


# ---------------------------------------------------------------------------
# Timeout, disconnect, and cancellation cleanup tests
# ---------------------------------------------------------------------------


def test_stream_timeout_stops_and_closes_handle_and_lease(local_harness, monkeypatch):
    payload = b"a" * (64 * 1024 * 3)
    video = local_harness.make_file("timeout.mp4", payload)
    opened_handles = []
    real_open = Path.open

    def tracking_open(self, *args, **kwargs):
        fh = real_open(self, *args, **kwargs)
        if self == video:
            opened_handles.append(fh)
        return fh

    monkeypatch.setattr(Path, "open", tracking_open)
    monkeypatch.setattr(preview, "PREVIEW_TIMEOUT", 0.0)
    monkeypatch.setattr(main, "DOWNLOAD_RESPONSE_TIMEOUT", 0.0)

    item = local_harness.make_job(video)

    async def scenario():
        resp_p = await preview.preview(_make_request("/api/preview"), item.id)
        assert await _consume(resp_p) == b""
        assert local_harness.preview_limiter.active == 0

        resp_d = await main.download(_make_request("/api/download"), item.id)
        assert await _consume(resp_d) == b""
        assert local_harness.download_limiter.active == 0

    asyncio.run(scenario())
    assert len(opened_handles) == 2
    assert all(fh.closed for fh in opened_handles)


@pytest.mark.parametrize("endpoint", ["download", "preview"])
def test_asgi_disconnect_closes_file_and_releases_lease(local_harness, monkeypatch, endpoint):
    payload = b"z" * (64 * 1024 * 4)
    video = local_harness.make_file(f"{endpoint}.mp4", payload)
    item = local_harness.make_job(video)
    opened_handles = []
    real_open = Path.open

    def tracking_open(self, *args, **kwargs):
        fh = real_open(self, *args, **kwargs)
        if self == video:
            opened_handles.append(fh)
        return fh

    monkeypatch.setattr(Path, "open", tracking_open)

    async def scenario():
        req = _make_request(f"/api/{endpoint}", asgi_version="2.3")
        if endpoint == "download":
            resp = await main.download(req, item.id)
        else:
            resp = await preview.preview(req, item.id)

        first_chunk_sent = asyncio.Event()

        async def receive():
            await first_chunk_sent.wait()
            return {"type": "http.disconnect"}

        async def send(message):
            if message["type"] == "http.response.body" and message.get("body"):
                first_chunk_sent.set()
            await asyncio.sleep(0)

        await resp(req.scope, receive, send)
        assert local_harness.download_limiter.active == 0
        assert local_harness.preview_limiter.active == 0

    asyncio.run(scenario())
    assert all(fh.closed for fh in opened_handles)


@pytest.mark.parametrize("endpoint", ["download", "preview"])
def test_asgi_send_error_closes_iterator_immediately(local_harness, monkeypatch, endpoint):
    video = local_harness.make_file("send_error.mp4", b"a" * (128 * 1024))
    item = local_harness.make_job(video)
    original_open = Path.open
    opened = []

    def track_open(path, *args, **kwargs):
        handle = original_open(path, *args, **kwargs)
        if path == video:
            opened.append(handle)
        return handle

    monkeypatch.setattr(Path, "open", track_open)

    async def scenario():
        req = _make_request(f"/api/{endpoint}", asgi_version="2.4")
        handler = main.download if endpoint == "download" else preview.preview
        response = await handler(req, item.id)

        async def receive():
            return {"type": "http.disconnect"}

        async def send(message):
            if message["type"] == "http.response.body" and message.get("body"):
                raise BrokenPipeError()

        from starlette.requests import ClientDisconnect

        with pytest.raises(ClientDisconnect):
            await response(req.scope, receive, send)
        assert len(opened) == 1 and opened[0].closed
        assert local_harness.download_limiter.active == 0
        assert local_harness.preview_limiter.active == 0

    asyncio.run(scenario())


def test_cancellation_during_open_closes_file_handle_and_releases_lease(tmp_path):
    video = tmp_path / "cancel_open.mp4"
    video.write_bytes(b"0123456789" * 100)
    limiter = CapacityLimiter(2)
    lease = limiter.try_acquire()
    assert lease is not None

    entered_open = threading.Event()
    allow_open_finish = threading.Event()
    closed_handles = []

    class SlowOpenPath:
        def open(self, mode="rb"):
            fh = video.open(mode)
            closed_handles.append(fh)
            entered_open.set()
            allow_open_finish.wait(timeout=2.0)
            return fh

    async def scenario():
        gen = preview.stream_local_file(SlowOpenPath(), 0, 1000, 10.0, lease)

        async def runner():
            async for _ in gen:
                pass

        task = asyncio.create_task(runner())
        while not entered_open.is_set():
            await asyncio.sleep(0.005)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert limiter.active == 0
        allow_open_finish.set()
        deadline = time.monotonic() + 2.0
        while not closed_handles[0].closed and time.monotonic() < deadline:
            await asyncio.sleep(0.005)

    asyncio.run(scenario())
    assert len(closed_handles) == 1
    assert closed_handles[0].closed


def test_cancellation_during_read_closes_file_handle_and_releases_lease(tmp_path):
    video = tmp_path / "cancel_read.mp4"
    video.write_bytes(b"0123456789" * 100)
    limiter = CapacityLimiter(2)
    lease = limiter.try_acquire()
    assert lease is not None

    entered_read = threading.Event()
    allow_read_finish = threading.Event()
    tracked = []

    class SlowReadFile:
        def __init__(self, fh):
            self._fh = fh
            self.closed = False

        def seek(self, pos):
            return self._fh.seek(pos)

        def read(self, n):
            entered_read.set()
            allow_read_finish.wait(timeout=2.0)
            return self._fh.read(n)

        def close(self):
            self.closed = True
            self._fh.close()

    class SlowReadPath:
        def open(self, mode="rb"):
            wrapper = SlowReadFile(video.open(mode))
            tracked.append(wrapper)
            return wrapper

    async def scenario():
        gen = preview.stream_local_file(SlowReadPath(), 0, 1000, 10.0, lease)

        async def runner():
            async for _ in gen:
                pass

        task = asyncio.create_task(runner())
        while not entered_read.is_set():
            await asyncio.sleep(0.005)
        task.cancel()
        allow_read_finish.set()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert limiter.active == 0

    asyncio.run(scenario())
    assert len(tracked) == 1
    assert tracked[0].closed


# ---------------------------------------------------------------------------
# Concurrent event-loop responsiveness test
# ---------------------------------------------------------------------------


@pytest.mark.parametrize("endpoint", ["download", "preview"])
def test_slow_disk_reads_do_not_block_event_loop(local_harness, monkeypatch, endpoint):
    payload = b"b" * (64 * 1024 * 4)
    video = local_harness.make_file(f"slow_{endpoint}.mp4", payload)
    item = local_harness.make_job(video)

    main_thread_id = threading.get_ident()
    read_thread_ids: set[int] = set()
    open_thread_ids: set[int] = set()
    close_thread_ids: set[int] = set()
    real_open = Path.open

    class SlowFile:
        def __init__(self, fh):
            self._fh = fh

        def seek(self, pos):
            return self._fh.seek(pos)

        def read(self, n):
            read_thread_ids.add(threading.get_ident())
            time.sleep(0.04)
            return self._fh.read(n)

        def close(self):
            close_thread_ids.add(threading.get_ident())
            return self._fh.close()

    def slow_open(self, *args, **kwargs):
        fh = real_open(self, *args, **kwargs)
        if self == video:
            open_thread_ids.add(threading.get_ident())
            return SlowFile(fh)
        return fh

    monkeypatch.setattr(Path, "open", slow_open)

    async def scenario():
        ticks = 0
        max_gap = 0.0
        done = asyncio.Event()

        async def ticker():
            nonlocal ticks, max_gap
            last = time.perf_counter()
            while not done.is_set():
                await asyncio.sleep(0.005)
                now = time.perf_counter()
                max_gap = max(max_gap, now - last)
                last = now
                ticks += 1

        tick_task = asyncio.create_task(ticker())
        try:
            if endpoint == "download":
                resp = await main.download(_make_request("/api/download"), item.id)
            else:
                resp = await preview.preview(_make_request("/api/preview"), item.id)
            data = await _consume(resp)
        finally:
            done.set()
            await tick_task

        assert data == payload
        # 4 chunks * 0.04s = ~0.16s of disk I/O; event loop must keep ticking smoothly.
        assert ticks >= 10
        assert max_gap < 0.035
        assert main_thread_id not in open_thread_ids
        assert main_thread_id not in read_thread_ids
        assert main_thread_id not in close_thread_ids
        assert local_harness.download_limiter.active == 0
        assert local_harness.preview_limiter.active == 0

    asyncio.run(scenario())
