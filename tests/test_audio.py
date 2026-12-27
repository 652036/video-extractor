"""Unit and API tests for public audio extraction."""

from __future__ import annotations

import asyncio
from contextlib import contextmanager
import os
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import httpx
from fastapi.testclient import TestClient
import pytest

from app import audio, main, preview
from app.engines import ytdlp
from app.jobs import JobStore
from app.network import policy_async_client
from app.resources import CapacityLimiter, SlidingWindowRateLimiter


def test_normalize_audio_format():
    assert audio.normalize_audio_format(None) == "original"
    assert audio.normalize_audio_format("") == "original"
    assert audio.normalize_audio_format(" MP3 ") == "mp3"
    assert audio.normalize_audio_format("m4a") == "m4a"
    with pytest.raises(ValueError):
        audio.normalize_audio_format("avi")


def test_audio_kind_recognizes_audio_and_rejects_non_audio():
    assert audio.audio_kind(b"ID3\x04\x00\x00\x00\x00\x00\x00" + b"\x00" * 32) == "mp3"
    assert audio.audio_kind(bytes([0xFF, 0xFB, 0x90, 0x64]) + b"\x00" * 32) == "mp3"
    assert audio.audio_kind(b"fLaC" + b"\x00" * 32) == "flac"
    assert audio.audio_kind(b"OggS" + b"\x00" * 32) == "ogg"
    assert audio.audio_kind(b"RIFF\x24\x00\x00\x00WAVEfmt " + b"\x00" * 24) == "wav"
    assert audio.audio_kind(b"\x00\x00\x00\x18ftypM4A \x00\x00\x00\x00M4A ") == "m4a"
    assert audio.audio_kind(b"\x00\x00\x00\x18ftypisom\x00\x00\x00\x00isom", "audio/mp4") == "m4a"
    assert audio.audio_kind(b"\x00\x00\x00\x18ftypisom\x00\x00\x00\x00isom", "video/mp4") == "video-mp4"
    assert audio.audio_kind(b"\x00\x00\x00\x18ftypisom\x00\x00\x00\x00isom", "video/mp4", allow_video_container=True) == "m4a"
    assert audio.audio_kind(b"\x1aE\xdf\xa3" + b"\x00" * 32, "audio/webm") == "weba"
    assert audio.audio_kind(b"\x1aE\xdf\xa3" + b"\x00" * 32, "video/webm") == "video-webm"
    assert audio.audio_kind(bytes([0xFF, 0xF1, 0x50, 0x80]) + b"\x00" * 32) == "aac"

    assert audio.audio_kind(b"<!doctype html><html><body>err</body></html>", "text/html") is None
    assert audio.audio_kind(b'{"error":"denied"}', "application/json") is None
    assert audio.audio_kind(b"ID3\x04\x00" + b"\x00" * 32, "text/html") is None
    assert audio.audio_kind(b"ID3\x04\x00" + b"\x00" * 32, "image/jpeg") is None
    assert audio.audio_kind(b"#EXTM3U\n#EXT-X-VERSION:3\n") == "hls"
    assert audio.audio_kind(b'<?xml version="1.0"?><MPD></MPD>') == "dash"


def test_probe_direct_audio_accepts_mp3_and_rejects_html():
    def _mock_client(body: bytes, content_type: str):
        class _Resp:
            status_code = 200
            headers = {"content-type": content_type, "content-length": str(len(body))}
            url = "https://cdn.example.com/track.mp3"

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def iter_bytes(self, chunk_size=4096):
                yield body

        class _Client:
            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def stream(self, method, url):
                return _Resp()

        return _Client()

    with (
        patch.object(audio, "ensure_allowed_url"),
        patch.object(audio, "policy_client", return_value=_mock_client(b"ID3\x04\x00" + b"\x00" * 80, "audio/mpeg")),
    ):
        res = audio.probe_direct_audio("https://cdn.example.com/track.mp3")
        assert res is not None
        assert res["ok"] is True
        assert res["ext"] == "mp3"
        assert res["audio_only"] is True
        assert res["preview_available"] is True

    with (
        patch.object(audio, "ensure_allowed_url"),
        patch.object(audio, "policy_client", return_value=_mock_client(b"<html>nope</html>", "text/html")),
    ):
        assert audio.probe_direct_audio("https://cdn.example.com/track.mp3") is None


def test_ytdlp_extract_audio_modes():
    def _fake_ydl_cls(info_obj):
        class _FakeYdl:
            def __init__(self, opts):
                self.opts = opts

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def extract_info(self, url, download=False):
                return info_obj

        return _FakeYdl

    audio_only_info = {
        "title": "Sample Audio",
        "ext": "m4a",
        "vcodec": "none",
        "acodec": "mp4a.40.2",
        "url": "https://cdn.example.com/audio.m4a",
        "protocol": "https",
        "filesize": 12345,
        "extractor_key": "Youtube",
    }
    with (
        patch.object(ytdlp, "ensure_allowed_url"),
        patch.object(ytdlp, "_install_policy_request_handler"),
        patch.object(ytdlp.yt_dlp, "YoutubeDL", _fake_ydl_cls(audio_only_info)),
    ):
        res = ytdlp.YtDlpEngine().extract_audio("https://www.youtube.com/watch?v=abc", target_format="original")
        assert res["ok"] is True
        assert res["audio_only"] is True
        assert res["needs_ffmpeg"] is False
        assert res["preview_available"] is True
        assert res["ext"] == "m4a"

        mp3_res = ytdlp.YtDlpEngine().extract_audio("https://www.youtube.com/watch?v=abc", target_format="mp3")
        assert mp3_res["ok"] is True
        assert mp3_res["needs_ffmpeg"] is True
        assert mp3_res["ext"] == "mp3"

    muxed_info = {
        "title": "Muxed Video",
        "ext": "mp4",
        "vcodec": "avc1",
        "acodec": "mp4a.40.2",
        "url": "https://cdn.example.com/video.mp4",
        "protocol": "https",
        "extractor_key": "Douyin",
    }
    with (
        patch.object(ytdlp, "ensure_allowed_url"),
        patch.object(ytdlp, "_install_policy_request_handler"),
        patch.object(ytdlp.yt_dlp, "YoutubeDL", _fake_ydl_cls(muxed_info)),
    ):
        res = ytdlp.YtDlpEngine().extract_audio("https://www.douyin.com/video/123", target_format="original")
        assert res["ok"] is True
        assert res["audio_only"] is False
        assert res["needs_ffmpeg"] is True
        assert res["preview_available"] is False
        assert res["ext"] == "m4a"

    silent_info = {
        "title": "Silent Video",
        "ext": "mp4",
        "vcodec": "avc1",
        "acodec": "none",
        "url": "https://cdn.example.com/silent.mp4",
        "protocol": "https",
    }
    with (
        patch.object(ytdlp, "ensure_allowed_url"),
        patch.object(ytdlp, "_install_policy_request_handler"),
        patch.object(ytdlp.yt_dlp, "YoutubeDL", _fake_ydl_cls(silent_info)),
    ):
        res = ytdlp.YtDlpEngine().extract_audio("https://example.com/silent", target_format="original")
        assert res["ok"] is False
        assert "音频轨道" in res["error"]


def test_api_audio_endpoints_and_guards():
    client = TestClient(main.app, base_url="http://127.0.0.1:8787")

    bad_fmt = client.post("/api/audio", json={"url": "https://example.com/a.mp3", "format": "flv"})
    assert bad_fmt.status_code == 200
    assert bad_fmt.json()["ok"] is False

    blocked = client.post("/api/audio", json={"url": "https://open.spotify.com/track/123"})
    assert blocked.status_code == 200
    assert blocked.json()["ok"] is False
    assert "DRM" in blocked.json()["error"] or "Spotify" in blocked.json()["error"]

    cross = client.post(
        "/api/audio",
        json={"url": "https://example.com/a.mp3"},
        headers={"Origin": "https://evil.example"},
    )
    assert cross.status_code == 403

    fake_result = {
        "ok": True,
        "media_type": "audio",
        "title": "Test Song",
        "ext": "m4a",
        "source_ext": "m4a",
        "filesize": 2048,
        "thumbnail": None,
        "extractor": "yt-dlp",
        "platform": "YouTube",
        "direct_url": "https://cdn.example.com/test.m4a",
        "page_url": "https://www.youtube.com/watch?v=test",
        "audio_only": True,
        "needs_ffmpeg": False,
        "preview_available": True,
        "http_headers": {},
        "_url_policy_checked": True,
    }

    async def _fake_run(*args, **kwargs):
        return fake_result

    with patch.object(main.EXTRACT_PROCESS_WORK, "run", side_effect=_fake_run):
        ok_resp = client.post("/api/audio", json={"url": "https://www.youtube.com/watch?v=test", "format": "original"})
    assert ok_resp.status_code == 200
    body = ok_resp.json()
    assert body["ok"] is True
    assert body["media_type"] == "audio"
    assert body["audio_only"] is True
    assert body["download_url"].startswith("/api/audio/download?job=")
    assert body["preview_url"].startswith("/api/audio/preview?job=")

    miss_prepare = client.post("/api/audio/download/prepare", json={"job": "0123456789abcdef"})
    assert miss_prepare.status_code == 404

    miss_preview = client.get("/api/audio/preview?job=0123456789abcdef")
    assert miss_preview.status_code == 404


def test_materialize_audio_fails_gracefully_without_ffmpeg(tmp_path: Path):
    job = main._AUDIO_JOBS.create(
        page_url="https://www.douyin.com/video/123",
        title="muxed",
        ext="m4a",
        filesize=None,
        thumbnail=None,
        extractor="yt-dlp",
        platform="抖音",
        direct_url="https://cdn.example.com/v.mp4",
        extra={
            "source_ext": "mp4",
            "audio_only": False,
            "needs_ffmpeg": True,
            "requested_format": "mp3",
            "http_headers": {},
        },
    )
    with (
        patch.object(audio, "ensure_allowed_url"),
        patch.object(audio, "ffmpeg_available", return_value=False),
        pytest.raises(RuntimeError, match="ffmpeg"),
    ):
        audio.materialize_audio(job)


def test_storage_bytes_sums_regular_files_and_ignores_symlinks_and_gitkeep(monkeypatch, tmp_path: Path):
    downloads = tmp_path / "downloads"
    nested = downloads / "nested"
    nested.mkdir(parents=True)
    outside = tmp_path / "outside"
    outside.mkdir()

    file_a = downloads / "track_a.mp3"
    file_b = nested / "track_b.m4a"
    file_a.write_bytes(b"a" * 123)
    file_b.write_bytes(b"b" * 456)
    (downloads / ".gitkeep").write_bytes(b"keep-root")
    (nested / ".gitkeep").write_bytes(b"keep-nested")

    outside_file = outside / "secret.bin"
    outside_file.write_bytes(b"x" * 9999)
    outside_dir = outside / "dir"
    outside_dir.mkdir()
    (outside_dir / "escape.mp3").write_bytes(b"y" * 8888)

    if hasattr(os, "symlink"):
        (downloads / "link_outside_file.mp3").symlink_to(outside_file)
        (downloads / "link_inside_file.mp3").symlink_to(file_a)
        (downloads / "link_outside_dir").symlink_to(outside_dir, target_is_directory=True)
        (downloads / "link_inside_dir").symlink_to(nested, target_is_directory=True)
        (downloads / "broken_link.mp3").symlink_to(tmp_path / "does_not_exist.mp3")

    monkeypatch.setattr(audio, "DOWNLOAD_DIR", downloads)
    assert audio._storage_bytes() == 123 + 456

    monkeypatch.setattr(audio, "DOWNLOAD_DIR", tmp_path / "missing_dir")
    assert audio._storage_bytes() == 0


def test_audio_preview_reuses_shared_client_across_range_requests_and_errors(monkeypatch, tmp_path: Path):
    mp3_payload = b"ID3\x04\x00\x00\x00\x00\x00\x00" + bytes(range(64))
    cookiefile = tmp_path / "audio_cookies.txt"
    cookiefile.write_text(
        "# Netscape HTTP Cookie File\n"
        "cdn.example.test\tFALSE\t/\tTRUE\t4102444800\tsid\tfake-audio\n",
        encoding="utf-8",
    )

    store = JobStore(ttl=3600.0, max_jobs=10, download_dir=tmp_path, cookie_upload_dir=tmp_path)
    limiter = CapacityLimiter(4)
    monkeypatch.setattr(main, "_AUDIO_JOBS", store)
    monkeypatch.setattr(main, "PREVIEW_RATE", SlidingWindowRateLimiter(limit=100, window=60.0))
    monkeypatch.setattr(main, "PREVIEW_ADMISSION", limiter)
    monkeypatch.setattr(main, "ensure_allowed_url", lambda _url: None)
    monkeypatch.setattr(preview, "_CLIENT", None)

    clients: list[httpx.AsyncClient] = []
    streams: list[httpx.AsyncByteStream] = []
    seen_ranges: list[str | None] = []
    seen_cookies: list[str] = []
    fail_upstream = [False]

    class _TrackedStream(httpx.AsyncByteStream):
        def __init__(self, body: bytes):
            self.body = body
            self.closed = False

        async def __aiter__(self):
            yield self.body

        async def aclose(self):
            self.closed = True

    def handler(req: httpx.Request) -> httpx.Response:
        seen_ranges.append(req.headers.get("range"))
        seen_cookies.append(req.headers.get("cookie", ""))
        if fail_upstream[0]:
            stream = _TrackedStream(b"upstream-error")
            streams.append(stream)
            return httpx.Response(500, stream=stream)
        stream = _TrackedStream(mp3_payload)
        streams.append(stream)
        return httpx.Response(
            206,
            headers={
                "Content-Type": "audio/mpeg",
                "Content-Range": f"bytes 0-{len(mp3_payload) - 1}/{len(mp3_payload)}",
                "Content-Length": str(len(mp3_payload)),
            },
            stream=stream,
        )

    def new_client(**kwargs):
        client = policy_async_client(transport=httpx.MockTransport(handler), **kwargs)
        clients.append(client)
        return client

    monkeypatch.setattr(preview, "policy_async_client", new_client)

    job = store.create(
        page_url="https://www.youtube.com/watch?v=audiotest",
        title="Range Audio",
        ext="mp3",
        filesize=len(mp3_payload),
        thumbnail=None,
        extractor="direct-audio",
        platform="example.test",
        direct_url="https://cdn.example.test/track.mp3",
        extra={
            "source_ext": "mp3",
            "audio_only": True,
            "preview_available": True,
            "cookiefile": str(cookiefile),
            "http_headers": {},
        },
    )

    async def scenario():
        transport = httpx.ASGITransport(app=main.app)
        try:
            async with httpx.AsyncClient(transport=transport, base_url="http://localhost") as client:
                for rng in ("bytes=0-15", "bytes=16-31", "bytes=32-47"):
                    resp = await client.get(f"/api/audio/preview?job={job.id}", headers={"Range": rng})
                    assert resp.status_code == 206
                    assert resp.content == mp3_payload

                assert len(clients) == 1
                assert not clients[0].is_closed
                assert len(clients[0].cookies) == 0
                assert seen_ranges == ["bytes=0-15", "bytes=16-31", "bytes=32-47"]
                assert seen_cookies == ["sid=fake-audio"] * 3
                assert all(s.closed for s in streams)
                assert limiter.active == 0

                fail_upstream[0] = True
                err_resp = await client.get(f"/api/audio/preview?job={job.id}", headers={"Range": "bytes=0-15"})
                assert err_resp.status_code == 502
                assert len(clients) == 1
                assert not clients[0].is_closed
                assert streams[-1].closed
                assert limiter.active == 0
        finally:
            await preview.close_client()

    asyncio.run(scenario())


@pytest.mark.parametrize("cancel", [False, True])
def test_audio_preview_releases_slot_if_cookie_setup_fails(monkeypatch, cancel):
    item = SimpleNamespace(extra={"preview_available": True}, direct_url="https://cdn.example.test/demo.mp3")
    limiter = CapacityLimiter(1)
    monkeypatch.setattr(main, "PREVIEW_ADMISSION", limiter)
    monkeypatch.setattr(main, "_AUDIO_JOBS", SimpleNamespace(get_with_expired=lambda _: (item, None)))

    async def fail_before_upstream(func, *args):
        assert func is main.current
        assert limiter.active == 1
        if cancel:
            raise asyncio.CancelledError()
        raise OSError("unavailable")

    monkeypatch.setattr(main.anyio.to_thread, "run_sync", fail_before_upstream)
    with pytest.raises(asyncio.CancelledError if cancel else main.HTTPException) as failure:
        asyncio.run(main.preview_audio(SimpleNamespace(client=None), "fake-test-job"))
    if not cancel:
        assert failure.value.status_code == 502
    assert limiter.active == 0


@pytest.mark.parametrize("disconnect_at", ["http.response.start", "http.response.body"])
def test_audio_preview_closes_upstream_on_send_failure(monkeypatch, disconnect_at):
    """A disconnect before the first body iteration still owns a live upstream response."""
    limiter = CapacityLimiter(1)
    item = SimpleNamespace(
        extra={"preview_available": True, "source_ext": "mp3"},
        direct_url="https://cdn.example.test/demo.mp3",
        page_url="https://www.example.test/audio",
        ext="mp3",
    )
    monkeypatch.setattr(main, "_AUDIO_JOBS", SimpleNamespace(get_with_expired=lambda _: (item, None)))
    monkeypatch.setattr(main, "PREVIEW_ADMISSION", limiter)
    monkeypatch.setattr(main, "PREVIEW_RATE", SlidingWindowRateLimiter(limit=10, window=60.0))
    monkeypatch.setattr(main, "current", main.CookieOpts)
    monkeypatch.setattr(main, "ensure_allowed_url", lambda _: None)
    monkeypatch.setattr(preview, "_get_client", lambda: None)

    class Stream(httpx.AsyncByteStream):
        closes = 0

        async def __aiter__(self):
            yield b"ID3" + bytes(128 * 1024)

        async def aclose(self):
            self.closes += 1

    stream = Stream()

    async def upstream(*_):
        return httpx.Response(200, headers={"Content-Type": "audio/mpeg"}, stream=stream)

    async def send(message):
        if message["type"] == disconnect_at:
            raise RuntimeError("client disconnected")

    async def receive():
        return {"type": "http.disconnect"}

    async def scenario():
        monkeypatch.setattr(main, "_open_upstream", upstream)
        response = await main.preview_audio(SimpleNamespace(client=None, headers={}), "fake-test-job")
        assert limiter.active == 1 and stream.closes == 0
        with pytest.raises(RuntimeError, match="client disconnected"):
            await response({"type": "http", "asgi": {"spec_version": "2.4"}}, receive, send)
        assert limiter.active == 0
        assert stream.closes == 1

    asyncio.run(scenario())
