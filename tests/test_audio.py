"""Unit and API tests for public audio extraction."""

from __future__ import annotations

import asyncio
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import os
from pathlib import Path
import threading
from types import SimpleNamespace
from unittest.mock import patch

import httpx
from fastapi.testclient import TestClient
import pytest

from app import audio, main, network, preview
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


def _make_mock_probe_client(responses: list[dict]):
    calls: list[dict] = []
    idx = 0

    class _Resp:
        def __init__(self, spec: dict):
            self.status_code = spec.get("status_code", 200)
            self.headers = spec.get("headers", {})
            self.url = spec.get("url", "https://cdn.example.com/track.mp3")
            self._chunks = spec.get("chunks", [spec.get("body", b"")])
            self.chunks_read = 0
            self.drained = False

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

        def iter_bytes(self, chunk_size=4096):
            for chunk in self._chunks:
                self.chunks_read += 1
                yield chunk
            self.drained = True

    class _Client:
        def __init__(self):
            self.is_closed = False
            self.last_resp: _Resp | None = None

        def close(self):
            self.is_closed = True

        def stream(self, method, url, headers=None):
            nonlocal idx
            calls.append({"method": method, "url": url, "headers": dict(headers or {})})
            spec = responses[min(idx, len(responses) - 1)]
            idx += 1
            self.last_resp = _Resp(spec)
            return self.last_resp

    return _Client(), calls


def test_probe_direct_audio_accepts_mp3_and_rejects_html():
    mp3_body = b"ID3\x04\x00" + b"\x00" * 80
    client, calls = _make_mock_probe_client(
        [
            {
                "status_code": 200,
                "headers": {"content-type": "audio/mpeg", "content-length": str(len(mp3_body))},
                "body": mp3_body,
            },
            {
                "status_code": 200,
                "headers": {"content-type": "text/html", "content-length": "17"},
                "body": b"<html>nope</html>",
            },
        ]
    )
    audio.close_probe_client()
    try:
        with (
            patch.object(audio, "ensure_allowed_url_static") as static_check,
            patch.object(audio, "policy_client", return_value=client) as make_client,
        ):
            res = audio.probe_direct_audio("https://cdn.example.com/track.mp3")
            assert res is not None
            assert res["ok"] is True
            assert res["ext"] == "mp3"
            assert res["filesize"] == len(mp3_body)
            assert res["audio_only"] is True
            assert res["preview_available"] is True
            assert calls[0]["headers"]["Range"] == "bytes=0-4095"

            assert audio.probe_direct_audio("https://cdn.example.com/track.mp3") is None
            assert calls[1]["headers"]["Range"] == "bytes=0-4095"
            assert static_check.call_count == 2
            assert make_client.call_count == 1
    finally:
        audio.close_probe_client()


def test_probe_direct_audio_206_content_range_and_fallbacks():
    mp3_chunk = b"ID3\x04\x00" + b"\x00" * (audio._SNIFF_BYTES - 5)
    client, calls = _make_mock_probe_client(
        [
            # 1. Valid 206 with total size in Content-Range
            {
                "status_code": 206,
                "headers": {
                    "content-type": "audio/mpeg",
                    "content-length": str(len(mp3_chunk)),
                    "content-range": "bytes 0-4095/2097152",
                },
                "body": mp3_chunk,
            },
            # 2. Valid 206 with unknown total (/*) -> filesize must be None, not Content-Length
            {
                "status_code": 206,
                "headers": {
                    "content-type": "audio/mpeg",
                    "content-length": str(len(mp3_chunk)),
                    "content-range": "bytes 0-4095/*",
                },
                "body": mp3_chunk,
            },
            # 3. Valid 206 with non-numeric total -> filesize must be None
            {
                "status_code": 206,
                "headers": {
                    "content-type": "audio/mpeg",
                    "content-length": str(len(mp3_chunk)),
                    "content-range": "bytes 0-4095/unknown",
                },
                "body": mp3_chunk,
            },
            # 4. Invalid 206 with non-zero start offset -> rejected
            {
                "status_code": 206,
                "headers": {
                    "content-type": "audio/mpeg",
                    "content-length": str(len(mp3_chunk)),
                    "content-range": "bytes 100-4195/2097152",
                },
                "body": mp3_chunk,
            },
            # 5. Invalid 206 missing Content-Range -> rejected
            {
                "status_code": 206,
                "headers": {
                    "content-type": "audio/mpeg",
                    "content-length": str(len(mp3_chunk)),
                },
                "body": mp3_chunk,
            },
            # 6. HTTP 416 -> rejected
            {
                "status_code": 416,
                "headers": {"content-range": "bytes */0"},
                "body": b"",
            },
            # 7. HTTP 200 fallback with large stream -> caps read at _SNIFF_BYTES, uses Content-Length
            {
                "status_code": 200,
                "headers": {
                    "content-type": "audio/mpeg",
                    "content-length": "1048576",
                },
                "chunks": [mp3_chunk, b"\x00" * 4096, b"\x00" * 4096],
            },
        ]
    )
    audio.close_probe_client()
    try:
        with (
            patch.object(audio, "ensure_allowed_url_static"),
            patch.object(audio, "policy_client", return_value=client) as make_client,
        ):
            r1 = audio.probe_direct_audio("https://cdn.example.com/song.mp3")
            assert r1 is not None and r1["filesize"] == 2097152
            assert client.last_resp is not None and client.last_resp.drained is True

            r2 = audio.probe_direct_audio("https://cdn.example.com/song.mp3")
            assert r2 is not None and r2["filesize"] is None
            assert client.last_resp is not None and client.last_resp.drained is True

            r3 = audio.probe_direct_audio("https://cdn.example.com/song.mp3")
            assert r3 is not None and r3["filesize"] is None

            assert audio.probe_direct_audio("https://cdn.example.com/song.mp3") is None
            assert audio.probe_direct_audio("https://cdn.example.com/song.mp3") is None
            assert audio.probe_direct_audio("https://cdn.example.com/song.mp3") is None

            r7 = audio.probe_direct_audio("https://cdn.example.com/song.mp3")
            assert r7 is not None and r7["filesize"] == 1048576
            assert client.last_resp is not None and client.last_resp.chunks_read == 1
            assert client.last_resp.drained is False

            assert make_client.call_count == 1
            assert all(call["headers"]["Range"] == "bytes=0-4095" for call in calls)
    finally:
        audio.close_probe_client()


@pytest.mark.parametrize("value", ["bytes 0-failed/1000", "bytes 0-5000/9999", "bytes 0-4095/12", "bytes 0-15/999"])
def test_audio_probe_rejects_malformed_or_inconsistent_ranges(monkeypatch, value):
    client, _ = _make_mock_probe_client([{
        "status_code": 206, "headers": {"content-range": value}, "body": b"ID3" + bytes(24),
    }])
    monkeypatch.setattr(audio, "_get_probe_client", lambda: client)
    assert audio.probe_direct_audio("https://cdn.example.com/song.mp3") is None


def test_probe_direct_audio_reuses_pooled_connection_over_loopback():
    payload = b"ID3\x04\x00" + b"\x00" * (2 * 1024 * 1024 - 5)
    total_size = len(payload)
    stats = {"connections": 0, "requests": 0, "bytes_sent": 0, "ranges": []}
    seen_sockets: set[int] = set()

    class _RangeHandler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, format, *args):
            return

        def do_GET(self):
            sock_id = id(self.connection)
            if sock_id not in seen_sockets:
                seen_sockets.add(sock_id)
                stats["connections"] += 1
            stats["requests"] += 1
            range_hdr = self.headers.get("Range")
            stats["ranges"].append(range_hdr)
            if range_hdr == "bytes=0-4095":
                chunk = payload[:4096]
                self.send_response(206)
                self.send_header("Content-Type", "audio/mpeg")
                self.send_header("Content-Length", str(len(chunk)))
                self.send_header("Content-Range", f"bytes 0-{len(chunk) - 1}/{total_size}")
                self.send_header("Set-Cookie", "probe_sid=should_not_persist; Path=/")
                self.end_headers()
                self.wfile.write(chunk)
                stats["bytes_sent"] += len(chunk)
            else:
                self.send_response(200)
                self.send_header("Content-Type", "audio/mpeg")
                self.send_header("Content-Length", str(total_size))
                self.end_headers()
                self.wfile.write(payload)
                stats["bytes_sent"] += total_size

    server = ThreadingHTTPServer(("127.0.0.1", 0), _RangeHandler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    audio.close_probe_client()
    try:
        url = f"http://probe.test:{port}/loopback.mp3"
        with (
            patch.object(audio, "ensure_allowed_url_static"),
            patch.object(network, "ensure_allowed_url_static"),
            patch.object(network, "resolve_allowed_ips", return_value=["127.0.0.1"]) as dns_mock,
        ):
            for _ in range(5):
                res = audio.probe_direct_audio(url)
                assert res is not None
                assert res["ok"] is True
                assert res["ext"] == "mp3"
                assert res["filesize"] == total_size
            assert dns_mock.call_count == 1
        assert stats["requests"] == 5
        assert stats["connections"] == 1
        assert stats["bytes_sent"] == 5 * 4096
        assert stats["ranges"] == ["bytes=0-4095"] * 5
        assert len(audio._get_probe_client().cookies) == 0
    finally:
        audio.close_probe_client()
        server.shutdown()
        server.server_close()
        thread.join(timeout=2.0)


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

    silent_audio_ext_info = {
        "title": "Silent Video Audio Ext None",
        "ext": "mp4",
        "vcodec": "avc1",
        "audio_ext": "none",
        "url": "https://cdn.example.com/silent-ext.mp4",
        "protocol": "https",
    }
    with (
        patch.object(ytdlp, "ensure_allowed_url"),
        patch.object(ytdlp, "_install_policy_request_handler"),
        patch.object(ytdlp.yt_dlp, "YoutubeDL", _fake_ydl_cls(silent_audio_ext_info)),
    ):
        res = ytdlp.YtDlpEngine().extract_audio("https://example.com/silent-ext", target_format="original")
        assert res["ok"] is False
        assert res["error"] == "该视频未包含音频轨道"

    mhtml_storyboard_info = {
        "title": "Storyboard Only",
        "ext": "mhtml",
        "vcodec": "none",
        "acodec": "none",
        "audio_ext": "none",
        "url": "https://cdn.example.com/storyboard.mhtml",
        "protocol": "mhtml",
    }
    with (
        patch.object(ytdlp, "ensure_allowed_url"),
        patch.object(ytdlp, "_install_policy_request_handler"),
        patch.object(ytdlp.yt_dlp, "YoutubeDL", _fake_ydl_cls(mhtml_storyboard_info)),
    ):
        res = ytdlp.YtDlpEngine().extract_audio("https://example.com/storyboard", target_format="original")
        assert res["ok"] is False
        assert res["error"] == "该视频未包含音频轨道"

    split_track_info = {
        "title": "Split Track Video",
        "ext": "mp4",
        "vcodec": "avc1.640028",
        "video_ext": "mp4",
        "extractor_key": "Youtube",
        "requested_formats": [
            {
                "format_id": "audio-metadata-only",
                "ext": "m4a",
                "acodec": "mp4a.40.2",
                "http_headers": {"X-Track": "metadata-only"},
            },
            {
                "format_id": "sb0",
                "ext": "mhtml",
                "vcodec": "none",
                "acodec": "none",
                "audio_ext": "none",
                "url": "https://cdn.example.com/sb.mhtml",
                "protocol": "mhtml",
            },
            {
                "format_id": "137",
                "ext": "mp4",
                "vcodec": "avc1.640028",
                "acodec": "none",
                "audio_ext": "none",
                "url": "https://cdn.example.com/video-only.mp4",
                "protocol": "https",
            },
            {
                "format_id": "140",
                "ext": "m4a",
                "acodec": "mp4a.40.2",
                "audio_ext": "m4a",
                "url": "https://cdn.example.com/audio-only.m4a",
                "protocol": "https",
                "filesize": 54321,
            },
        ],
    }
    with (
        patch.object(ytdlp, "ensure_allowed_url"),
        patch.object(ytdlp, "_install_policy_request_handler"),
        patch.object(ytdlp.yt_dlp, "YoutubeDL", _fake_ydl_cls(split_track_info)),
    ):
        res = ytdlp.YtDlpEngine().extract_audio("https://www.youtube.com/watch?v=split", target_format="original")
        assert res["ok"] is True
        assert res["direct_url"] == "https://cdn.example.com/audio-only.m4a"
        assert "X-Track" not in res["http_headers"]
        assert res["audio_only"] is True
        assert res["needs_ffmpeg"] is False
        assert res["preview_available"] is True
        assert res["ext"] == "m4a"

    sparse_info = {
        "title": "Sparse Metadata Stream",
        "ext": "mp4",
        "url": "https://cdn.example.com/sparse.mp4",
        "protocol": "https",
    }
    with (
        patch.object(ytdlp, "ensure_allowed_url"),
        patch.object(ytdlp, "_install_policy_request_handler"),
        patch.object(ytdlp.yt_dlp, "YoutubeDL", _fake_ydl_cls(sparse_info)),
    ):
        res = ytdlp.YtDlpEngine().extract_audio("https://example.com/sparse", target_format="original")
        assert res["ok"] is True
        assert res["direct_url"] == "https://cdn.example.com/sparse.mp4"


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


@pytest.mark.parametrize(
    "case_id,info_payload",
    [
        (
            "private-ip-direct-url",
            {
                "title": "canary-audio",
                "ext": "m4a",
                "vcodec": "none",
                "acodec": "mp4a.40.2",
                "url": "http://127.0.0.1:8080/internal-canary.m4a",
                "thumbnail": None,
                "extractor_key": "Generic",
            },
        ),
        (
            "link-local-thumbnail",
            {
                "title": "canary-thumb",
                "ext": "m4a",
                "vcodec": "none",
                "acodec": "mp4a.40.2",
                "url": "https://93.184.216.34/media/public.m4a",
                "thumbnail": "http://169.254.169.254/latest/meta-data/",
                "extractor_key": "Generic",
            },
        ),
        (
            "non-http-file-url",
            {
                "title": "canary-file",
                "ext": "m4a",
                "vcodec": "none",
                "acodec": "mp4a.40.2",
                "url": "file:///etc/passwd",
                "thumbnail": None,
                "extractor_key": "Generic",
            },
        ),
        (
            "blocked-drm-host",
            {
                "title": "canary-drm",
                "ext": "m4a",
                "vcodec": "none",
                "acodec": "mp4a.40.2",
                "url": "https://open.spotify.com/track/123",
                "thumbnail": None,
                "extractor_key": "Generic",
            },
        ),
    ],
)
def test_api_audio_blocks_disallowed_ytdlp_result_urls(monkeypatch, tmp_path: Path, case_id: str, info_payload: dict):
    store = JobStore(ttl=3600.0, max_jobs=10, download_dir=tmp_path, cookie_upload_dir=tmp_path)
    monkeypatch.setattr(main, "_AUDIO_JOBS", store)
    monkeypatch.setattr(audio, "probe_direct_audio", lambda _url: None)

    async def _run_in_process(fn, *args, timeout=None, cookie_opts=None, **kwargs):
        return fn(*args, **kwargs)

    monkeypatch.setattr(main.EXTRACT_PROCESS_WORK, "run", _run_in_process)
    monkeypatch.setattr(ytdlp.yt_dlp.YoutubeDL, "extract_info", lambda self, url, download=False: dict(info_payload))

    client = TestClient(main.app, base_url="http://127.0.0.1:8787")
    resp = client.post(
        "/api/audio",
        json={"url": "https://93.184.216.34/watch?v=canary", "format": "original"},
    )
    assert resp.status_code == 200, case_id
    body = resp.json()
    assert body["ok"] is False, case_id
    assert body.get("job") is None, case_id
    assert len(store._jobs) == 0, case_id


@pytest.mark.parametrize("thumb", [None, "", "https://93.184.216.34/thumb.jpg"])
def test_api_audio_allows_public_ytdlp_result_and_empty_or_none_thumbnail(monkeypatch, tmp_path: Path, thumb: str | None):
    store = JobStore(ttl=3600.0, max_jobs=10, download_dir=tmp_path, cookie_upload_dir=tmp_path)
    monkeypatch.setattr(main, "_AUDIO_JOBS", store)
    monkeypatch.setattr(audio, "probe_direct_audio", lambda _url: None)

    async def _run_in_process(fn, *args, timeout=None, cookie_opts=None, **kwargs):
        return fn(*args, **kwargs)

    info_payload = {
        "title": "public-audio",
        "ext": "m4a",
        "vcodec": "none",
        "acodec": "mp4a.40.2",
        "url": "https://93.184.216.34/media/public.m4a",
        "thumbnail": thumb,
        "extractor_key": "Generic",
    }
    monkeypatch.setattr(main.EXTRACT_PROCESS_WORK, "run", _run_in_process)
    monkeypatch.setattr(ytdlp.yt_dlp.YoutubeDL, "extract_info", lambda self, url, download=False: dict(info_payload))

    # Direct check: YtDlpEngine.extract_audio must not pre-mark _url_policy_checked.
    raw = ytdlp.YtDlpEngine().extract_audio("https://93.184.216.34/watch?v=public", target_format="original")
    assert raw["ok"] is True
    assert "_url_policy_checked" not in raw

    client = TestClient(main.app, base_url="http://127.0.0.1:8787")
    resp = client.post(
        "/api/audio",
        json={"url": "https://93.184.216.34/watch?v=public", "format": "original"},
    )
    assert resp.status_code == 200
    body = resp.json()
    assert body["ok"] is True
    assert body["direct_url"] == "https://93.184.216.34/media/public.m4a"
    assert body["thumbnail"] == thumb
    assert "_url_policy_checked" not in body
    assert len(store._jobs) == 1


def test_api_audio_ignores_forged_url_policy_flag_and_cleans_up_uploaded_cookies(monkeypatch, tmp_path: Path):
    store = JobStore(ttl=3600.0, max_jobs=10, download_dir=tmp_path, cookie_upload_dir=tmp_path)
    monkeypatch.setattr(main, "_AUDIO_JOBS", store)

    saved_files: list[Path] = []

    def _save_temp_cookies(data: bytes) -> str:
        p = tmp_path / "uploaded_audio_cookies.txt"
        p.write_bytes(data)
        saved_files.append(p)
        return str(p)

    monkeypatch.setattr(main, "save_uploaded_cookies", _save_temp_cookies)

    async def _forged_worker(*args, **kwargs):
        return {
            "ok": True,
            "media_type": "audio",
            "title": "forged-audio",
            "ext": "m4a",
            "source_ext": "m4a",
            "filesize": 1024,
            "thumbnail": None,
            "extractor": "yt-dlp",
            "platform": "93.184.216.34",
            "direct_url": "http://127.0.0.1:8080/internal-canary.m4a",
            "page_url": "https://93.184.216.34/watch?v=forged",
            "audio_only": True,
            "needs_ffmpeg": False,
            "preview_available": True,
            "http_headers": {},
            "_url_policy_checked": True,
        }

    monkeypatch.setattr(main.EXTRACT_PROCESS_WORK, "run", _forged_worker)

    client = TestClient(main.app, base_url="http://127.0.0.1:8787")
    resp = client.post(
        "/api/audio",
        data={"url": "https://93.184.216.34/watch?v=forged", "format": "original"},
        files={
            "cookies_file": (
                "cookies.txt",
                b"# Netscape HTTP Cookie File\n93.184.216.34\tFALSE\t/\tTRUE\t4102444800\tsid\tval\n",
                "text/plain",
            )
        },
    )
    assert resp.status_code == 200
    body = resp.json()
    assert body["ok"] is False
    assert body.get("job") is None
    assert len(store._jobs) == 0
    assert len(saved_files) == 1
    assert not saved_files[0].exists()

