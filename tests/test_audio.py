"""Unit and API tests for public audio extraction."""

from __future__ import annotations

from contextlib import contextmanager
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import httpx
from fastapi.testclient import TestClient
import pytest

from app import audio, main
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
