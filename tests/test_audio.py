"""Unit and API tests for public audio extraction."""

from __future__ import annotations

from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import threading
from types import SimpleNamespace
from unittest.mock import patch

import httpx
from fastapi.testclient import TestClient
import pytest

from app import audio, main, network
from app.engines import ytdlp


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
