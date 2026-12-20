"""Unit and FastAPI endpoint tests for video-extractor."""

from __future__ import annotations

import asyncio
import json
import os
import time
from pathlib import Path

import httpx
import pytest
import yt_dlp
from fastapi.testclient import TestClient
from yt_dlp.utils import DownloadError

from app.config import COOKIE_UPLOAD_DIR, get_allowed_hosts, parse_host_header
from app.cookies import MAX_COOKIE_FILE_BYTES, resolve_local_path, save_uploaded_cookies
from app.download import _cleanup_stem, materialize
from app.engines.sharepage import _media_urls, _parse_kuaishou_html
from app import preview as preview_mod
from app.engines.ytdlp import (
    YtDlpEngine,
    _DownloadBudget,
    _cleanup_download_artifacts,
    _pick_preview_format,
    _ydl_opts,
)
from app.extract import extract_media
from app.jobs import Job, JobStore
from app.main import (
    MAX_PARSE_BODY_BYTES,
    _CrossOriginWorkMiddleware,
    _download_range,
    app,
)
from app.network import BlockedUrlError, blocked_result_url, policy_async_client, policy_client
from app.preview import _bounded_range, _local_range
from app.resources import CapacityLimiter, ProcessWork, SlidingWindowRateLimiter
from app.urls import aweme_id_of, is_douyin, is_kuaishou, photo_id_of, ytdlp_url
from app.util import (
    extract_url,
    hostname_of,
    is_blocked,
    is_hls,
    is_public_platform_url,
    looks_like_login_error,
    sanitize_filename,
)


def test_extract_url_cn_slogans_and_encoded_queries():
    assert (
        extract_url("抖音公开视频：https://v.douyin.com/N-PiO4_whQo/复制此链接")
        == "https://v.douyin.com/N-PiO4_whQo"
    )
    assert (
        extract_url("看看这个https://www.bilibili.com/video/BV19uTtzvE2X/很棒！")
        == "https://www.bilibili.com/video/BV19uTtzvE2X"
    )
    # Must NOT corrupt percent-encoded query parameters
    signed = "https://example.com/watch?sig=a%2Fb%3Dc%26d%2Be&redirect=https%3A%2F%2Ffoo.bar"
    assert extract_url(signed) == signed
    # Fully percent-encoded URL should still decode
    assert extract_url("https%3A%2F%2Fyoutu.be%2Fabc123") == "https://youtu.be/abc123"
    # Uppercase scheme normalized
    assert extract_url("HTTPS://www.douyin.com/video/123") == "https://www.douyin.com/video/123"


def test_helpers_and_blocklist():
    assert hostname_of("https://www.douyin.com/video/1") == "douyin.com"
    assert is_blocked("https://www.netflix.com/title/1") == "Netflix"
    assert is_blocked("https://v.qq.com/x/cover/abc.html") == "腾讯视频"
    assert is_blocked("https://channels.weixin.qq.com/web/pages/feed") is not None
    assert is_blocked("https://www.amazon.com/gp/video/detail/123") == "Prime Video"
    assert is_blocked("https://notamazon.com/gp/video/detail/123") is None
    assert is_blocked("https://tv.apple.com/show/123") == "Apple TV+"
    assert is_blocked("https://www.douyin.com/video/1") is None
    assert sanitize_filename("a:b/c") == "a_b_c"
    assert is_hls("https://cdn.example/a.m3u8")
    assert is_douyin("https://www.iesdouyin.com/share/video/1")
    assert is_kuaishou("https://www.kuaishou.com/short-video/abc")
    assert is_public_platform_url("https://vimeo.com/1084537")
    assert is_public_platform_url("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
    assert not is_public_platform_url("https://www.youtube.com/redirect?q=https://netflix.com")
    assert not is_public_platform_url("https://redirector.example/next")
    assert aweme_id_of("https://www.douyin.com/video/987654") == "987654"
    assert photo_id_of("https://www.kuaishou.com/short-video/photoXYZ") == "photoXYZ"
    assert ytdlp_url("https://www.iesdouyin.com/share/video/987654") == "https://www.douyin.com/video/987654"
    # Kuaishou fallback when expanded URL lost photoId
    assert (
        ytdlp_url("https://www.kuaishou.com/short-video/3xkn2z3x3wnbhdw", "https://www.kuaishou.com/login")
        == "https://www.kuaishou.com/short-video/3xkn2z3x3wnbhdw"
    )


@pytest.mark.usefixtures("mock_public_dns")
def test_policy_client_stops_before_blocked_redirect_hop():
    seen = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(str(request.url))
        return httpx.Response(302, headers={"Location": "https://www.netflix.com/title/1"})

    with policy_client(transport=httpx.MockTransport(handler), follow_redirects=True) as client:
        with pytest.raises(BlockedUrlError):
            client.get("https://example.invalid/redirect")

    assert seen == ["https://example.invalid/redirect"]


@pytest.mark.usefixtures("mock_public_dns")
def test_policy_client_preserves_allowed_redirects():
    seen = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(str(request.url))
        if len(seen) == 1:
            return httpx.Response(302, headers={"Location": "https://cdn.example.invalid/video.mp4"})
        return httpx.Response(200, content=b"video")

    with policy_client(transport=httpx.MockTransport(handler), follow_redirects=True) as client:
        response = client.get("https://example.invalid/redirect")

    assert response.status_code == 200
    assert seen == ["https://example.invalid/redirect", "https://cdn.example.invalid/video.mp4"]


@pytest.mark.usefixtures("mock_public_dns")
def test_extractor_result_urls_share_blocklist():
    result = {
        "page_url": "https://example.invalid/watch/1",
        "direct_url": "https://channels.weixin.qq.com/video.mp4",
    }
    assert blocked_result_url(result) == ("direct_url", "微信视频号（不支持登录抓取 / MITM）")
    assert blocked_result_url({"direct_url": "https://cdn.example.invalid/video.mp4"}) is None


def test_looks_like_login_error():
    assert looks_like_login_error("HTTP Error 401: Unauthorized")
    assert looks_like_login_error("Sign in to confirm you're not a bot")
    assert looks_like_login_error("Fresh cookies are needed")
    assert not looks_like_login_error("HTTP Error 404: Not Found")


def test_kuaishou_init_state_parser_and_media_ranking():
    payload = {
        "obfuscatedKey": {
            "photo": {
                "caption": "《测试快手视频》",
                "mainMvUrls": [
                    {"cdn": "tymov2.a.kwimgs.com", "url": "https://tymov2.a.kwimgs.com/upic/test.mp4?di=123"}
                ],
                "coverUrls": [
                    {"cdn": "p2.a.yximgs.com", "url": "https://p2.a.yximgs.com/upic/cover.jpg"}
                ],
            }
        }
    }
    html = f"<script>window.INIT_STATE = {json.dumps(payload, ensure_ascii=False)};</script>"
    res = _parse_kuaishou_html("https://v.m.chenzhongtech.com/fw/photo/abc123", html)
    assert res is not None
    assert res["ok"] is True
    assert res["title"] == "《测试快手视频》"
    assert res["direct_url"] == "https://tymov2.a.kwimgs.com/upic/test.mp4?di=123"
    assert res["thumbnail"] == "https://p2.a.yximgs.com/upic/cover.jpg"

    # Encrypted remux placeholder should be ranked below direct kwimgs MP4
    raw_text = (
        '"https://v1-vod.kwaicdn.com/vod-rt-remux/hls-ts/v0/REALTIME_REMUX_TS_4999/enc_123_b.mp4" '
        '"https://tymov2.a.kwimgs.com/upic/2026/video_b.mp4?di=1"'
    )
    ranked = _media_urls(raw_text)
    assert ranked[0].startswith("https://tymov2.a.kwimgs.com/")


def test_pick_preview_format_prefers_progressive_mp4():
    formats = [
        {"url": "https://cdn/v.mp4", "ext": "mp4", "vcodec": "avc1", "acodec": "none", "height": 1080},
        {"url": "https://cdn/hls.m3u8", "ext": "mp4", "vcodec": "avc1", "acodec": "mp4a", "height": 720},
        {
            "url": "https://cdn/prog360.mp4",
            "ext": "mp4",
            "vcodec": "avc1",
            "acodec": "mp4a",
            "height": 360,
            "http_headers": {"Referer": "https://example.com/"},
        },
        {"url": "https://cdn/prog240.webm", "ext": "webm", "vcodec": "vp9", "acodec": "opus", "height": 480},
    ]
    url, hdrs = _pick_preview_format(formats)
    assert url == "https://cdn/prog360.mp4"
    assert hdrs == {"Referer": "https://example.com/"}


@pytest.mark.parametrize(
    "formats,expected_url",
    [
        # Multi-resolution muxed MP4 picks highest height
        (
            [
                {"url": "https://cdn/360.mp4", "ext": "mp4", "vcodec": "avc1", "acodec": "mp4a", "height": 360},
                {"url": "https://cdn/720.mp4", "ext": "mp4", "vcodec": "avc1", "acodec": "mp4a", "height": 720},
                {"url": "https://cdn/1080.webm", "ext": "webm", "vcodec": "vp9", "acodec": "opus", "height": 1080},
            ],
            "https://cdn/720.mp4",
        ),
        # Omitted/None codecs allowed when no separate audio-only track exists
        (
            [
                {"url": "https://cdn/prog.mp4", "ext": "mp4", "height": 720},
                {"url": "https://cdn/prog480.mp4", "ext": "mp4", "vcodec": None, "acodec": None, "height": 480},
            ],
            "https://cdn/prog.mp4",
        ),
        # Omitted codecs rejected when separate audio-only track indicates split stream
        (
            [
                {"url": "https://cdn/unknown.mp4", "ext": "mp4", "height": 1080},
                {"url": "https://cdn/audio.m4a", "ext": "m4a", "vcodec": "none", "acodec": "mp4a"},
            ],
            None,
        ),
        # Confirmed explicit muxed stream outranks unknown-codec MP4
        (
            [
                {"url": "https://cdn/unknown720.mp4", "ext": "mp4", "height": 720},
                {"url": "https://cdn/muxed360.webm", "ext": "webm", "vcodec": "vp9", "acodec": "opus", "height": 360},
            ],
            "https://cdn/muxed360.webm",
        ),
        # Genuinely silent source (no audio anywhere) falls back to highest progressive video-only
        (
            [
                {"url": "https://cdn/silent480.mp4", "ext": "mp4", "vcodec": "avc1", "acodec": "none", "height": 480},
                {"url": "https://cdn/silent1080.mp4", "ext": "mp4", "vcodec": "avc1", "acodec": "NONE", "height": 1080},
            ],
            "https://cdn/silent1080.mp4",
        ),
        # Split tracks without muxed fallback return None
        (
            [
                {"url": "https://cdn/v1080.mp4", "ext": "mp4", "vcodec": "avc1", "acodec": "none", "height": 1080},
                {"url": "https://cdn/a.m4a", "ext": "m4a", "vcodec": "none", "acodec": "mp4a"},
            ],
            None,
        ),
        # Split tracks with muxed WebM fallback return WebM
        (
            [
                {"url": "https://cdn/v1080.mp4", "ext": "mp4", "vcodec": "avc1", "acodec": "none", "height": 1080},
                {"url": "https://cdn/a.m4a", "ext": "m4a", "vcodec": "none", "acodec": "mp4a"},
                {"url": "https://cdn/muxed480.webm", "ext": "webm", "vcodec": "vp9", "acodec": "opus", "height": 480},
            ],
            "https://cdn/muxed480.webm",
        ),
        # .mpd manifest with protocol=https and non-progressive protocols excluded
        (
            [
                {"url": "https://cdn/manifest.mpd", "ext": "mp4", "protocol": "https", "vcodec": "avc1", "acodec": "mp4a", "height": 1080},
                {"url": "https://cdn/hls.mp4", "ext": "mp4", "protocol": "hls", "vcodec": "avc1", "acodec": "mp4a", "height": 1080},
                {"url": "https://cdn/dash.mp4", "ext": "mp4", "protocol": "dash", "vcodec": "avc1", "acodec": "mp4a", "height": 1080},
                {"url": "https://cdn/ism.mp4", "ext": "mp4", "protocol": "ism", "vcodec": "avc1", "acodec": "mp4a", "height": 1080},
                {"url": "https://cdn/f4m.mp4", "ext": "mp4", "protocol": "f4m", "vcodec": "avc1", "acodec": "mp4a", "height": 1080},
                {"url": "https://cdn/prog360.mp4", "ext": "mp4", "protocol": "https", "vcodec": "avc1", "acodec": "mp4a", "height": 360},
            ],
            "https://cdn/prog360.mp4",
        ),
        # Uppercase NONE in vcodec or acodec excluded
        (
            [
                {"url": "https://cdn/v_upper.mp4", "ext": "mp4", "vcodec": "avc1", "acodec": "NONE", "height": 1080},
                {"url": "https://cdn/a_upper.mp4", "ext": "mp4", "vcodec": "NONE", "acodec": "mp4a", "height": 0},
            ],
            None,
        ),
        # Split tracks where audio-only m4a omits both vcodec and acodec must NOT fall back to silent video
        (
            [
                {"url": "https://cdn/v1080.mp4", "ext": "mp4", "vcodec": "avc1", "acodec": "none", "height": 1080},
                {"url": "https://cdn/a128.m4a", "ext": "m4a"},
            ],
            None,
        ),
        # Split tracks where audio-only webm omits vcodec (detected via resolution/abr) must NOT be picked
        (
            [
                {"url": "https://cdn/v1080.mp4", "ext": "mp4", "vcodec": "avc1", "acodec": "none", "height": 1080},
                {"url": "https://cdn/audio.webm", "ext": "webm", "resolution": "audio only", "abr": 128},
            ],
            None,
        ),
        # Split tracks where audio-only webm omits vcodec/acodec (detected via video_ext/audio_ext)
        (
            [
                {"url": "https://cdn/unknown1080.mp4", "ext": "mp4", "height": 1080},
                {"url": "https://cdn/audio.webm", "ext": "webm", "video_ext": "none", "audio_ext": "webm"},
            ],
            None,
        ),
        # Muxed MP4 with omitted acodec but audio_ext/abr metadata qualifies for tier 2 over separate audio
        (
            [
                {"url": "https://cdn/v1080.mp4", "ext": "mp4", "vcodec": "avc1", "acodec": "none", "height": 1080},
                {"url": "https://cdn/a128.m4a", "ext": "m4a", "vcodec": "none", "abr": 128},
                {"url": "https://cdn/muxed720.mp4", "ext": "mp4", "vcodec": "avc1", "audio_ext": "mp4", "height": 720},
            ],
            "https://cdn/muxed720.mp4",
        ),
        # Storyboard mhtml with vcodec=none, acodec=none does NOT disable preview on genuinely silent video
        (
            [
                {"url": "https://cdn/silent720.mp4", "ext": "mp4", "vcodec": "avc1", "acodec": "none", "height": 720},
                {"url": "https://cdn/sb0.mhtml", "ext": "mhtml", "vcodec": "none", "acodec": "none"},
            ],
            "https://cdn/silent720.mp4",
        ),
        # Malformed abr/asr values (None, bad strings, booleans, non-positive) never raise or spoof audio
        (
            [
                {
                    "url": "https://cdn/silent720.mp4",
                    "ext": "mp4",
                    "vcodec": "avc1",
                    "acodec": "none",
                    "height": 720,
                    "abr": True,
                    "asr": "not-a-number",
                },
                {
                    "url": "https://cdn/sb.mhtml",
                    "ext": "mhtml",
                    "vcodec": "none",
                    "acodec": None,
                    "abr": False,
                    "asr": 0,
                },
            ],
            "https://cdn/silent720.mp4",
        ),
        # Twitter/X: HLS m3u8_native audio-only track does NOT block progressive MP4 without vcodec/acodec
        (
            [
                {
                    "format_id": "hls-audio-128000",
                    "url": "https://video.twimg.com/ext_tw_video/1/pu/pl/audio.m3u8",
                    "ext": "mp4",
                    "protocol": "m3u8_native",
                    "vcodec": "none",
                    "acodec": "mp4a.40.2",
                },
                {
                    "format_id": "http-2176",
                    "url": "https://video.twimg.com/ext_tw_video/1/pu/vid/720x1280/prog.mp4",
                    "ext": "mp4",
                    "protocol": "https",
                    "height": 720,
                },
            ],
            "https://video.twimg.com/ext_tw_video/1/pu/vid/720x1280/prog.mp4",
        ),
        # Explicit acodec=none progressive video still fails preview when only HLS audio exists
        (
            [
                {
                    "url": "https://cdn/v1080.mp4",
                    "ext": "mp4",
                    "protocol": "https",
                    "vcodec": "avc1",
                    "acodec": "none",
                    "height": 1080,
                },
                {
                    "url": "https://cdn/audio.m3u8",
                    "ext": "mp4",
                    "protocol": "m3u8_native",
                    "vcodec": "none",
                    "acodec": "mp4a",
                },
            ],
            None,
        ),
        # Omitted-vcodec muxed MP4 with positive height/width/vbr/fps qualifies for tier 2 over separate audio
        (
            [
                {"url": "https://cdn/v1080.mp4", "ext": "mp4", "vcodec": "avc1", "acodec": "none", "height": 1080},
                {"url": "https://cdn/a128.m4a", "ext": "m4a", "vcodec": "none", "acodec": "mp4a"},
                {"url": "https://cdn/muxed_no_vcodec.mp4", "ext": "mp4", "acodec": "mp4a", "height": 720},
            ],
            "https://cdn/muxed_no_vcodec.mp4",
        ),
        # Omitted-vcodec muxed MP4 detected via video_ext/fps + abr qualifies for tier 2
        (
            [
                {"url": "https://cdn/a128.m4a", "ext": "m4a", "vcodec": "none", "acodec": "mp4a"},
                {"url": "https://cdn/muxed_fps.mp4", "ext": "mp4", "fps": 30, "abr": 128},
            ],
            "https://cdn/muxed_fps.mp4",
        ),
        # Malformed video metadata (booleans, zero, negative, bad strings) never trigger tier 2
        (
            [
                {"url": "https://cdn/a128.m4a", "ext": "m4a", "vcodec": "none", "acodec": "mp4a"},
                {
                    "url": "https://cdn/bad_video_meta.mp4",
                    "ext": "mp4",
                    "acodec": "mp4a",
                    "height": True,
                    "width": 0,
                    "vbr": -10,
                    "fps": "not-a-number",
                },
            ],
            None,
        ),
        # audio_ext=none progressive video with omitted acodec must NOT leak into preview when HLS audio exists
        (
            [
                {
                    "url": "https://cdn/v1080_audio_ext_none.mp4",
                    "ext": "mp4",
                    "protocol": "https",
                    "vcodec": "avc1",
                    "audio_ext": "none",
                    "height": 1080,
                },
                {
                    "url": "https://cdn/audio.m3u8",
                    "ext": "mp4",
                    "protocol": "m3u8_native",
                    "vcodec": "none",
                    "acodec": "mp4a",
                },
            ],
            None,
        ),
        # Genuinely silent progressive video with audio_ext=none and no audio tracks remains previewable (tier 0)
        (
            [
                {
                    "url": "https://cdn/silent_audio_ext_none.mp4",
                    "ext": "mp4",
                    "protocol": "https",
                    "vcodec": "avc1",
                    "audio_ext": "none",
                    "height": 720,
                },
            ],
            "https://cdn/silent_audio_ext_none.mp4",
        ),
        # Conflicting metadata (valid acodec alongside audio_ext=none): positive codec confirmation wins
        (
            [
                {"url": "https://cdn/a128.m4a", "ext": "m4a", "vcodec": "none", "acodec": "mp4a"},
                {
                    "url": "https://cdn/conflict_muxed720.mp4",
                    "ext": "mp4",
                    "protocol": "https",
                    "vcodec": "avc1",
                    "acodec": "mp4a",
                    "audio_ext": "none",
                    "height": 720,
                },
            ],
            "https://cdn/conflict_muxed720.mp4",
        ),
    ],
)
def test_pick_preview_format_matrix(formats, expected_url):
    url, _hdrs = _pick_preview_format(formats)
    assert url == expected_url


def test_ytdlp_extract_offline_preview_and_merge_classification(monkeypatch):
    real_ydl_cls = yt_dlp.YoutubeDL

    def run_with_info(info: dict) -> dict:
        class FakeYdl:
            def __init__(self, _opts):
                pass

            def __enter__(self):
                return self

            def __exit__(self, *args):
                pass

            def extract_info(self, _url, download=False):
                return info

            def build_request_director(self, *_args, **_kwargs):
                return None

        monkeypatch.setattr("app.engines.ytdlp.yt_dlp.YoutubeDL", FakeYdl)
        return YtDlpEngine().extract("https://www.youtube.com/watch?v=dQw4w9WgXcQ")

    # 1. Split-only tracks (including omitted vcodec + uppercase NONE acodec) must NOT leak direct_url
    split_only = run_with_info(
        {
            "title": "Split Only",
            "url": "https://media.test/video_only.mp4",
            "ext": "mp4",
            "vcodec": None,
            "acodec": "NONE",
            "formats": [
                {"url": "https://media.test/video_only.mp4", "ext": "mp4", "vcodec": None, "acodec": "NONE", "height": 1080},
                {"url": "https://media.test/audio_only.m4a", "ext": "m4a", "vcodec": "NONE", "acodec": "mp4a"},
            ],
        }
    )
    assert split_only["ok"] is True
    assert split_only["needs_merge"] is True
    assert split_only["direct_url"] == "https://media.test/video_only.mp4"
    assert split_only["preview_direct_url"] is None

    # 2. Split tracks with muxed progressive fallback select the muxed URL
    split_with_muxed = run_with_info(
        {
            "title": "Split With Muxed",
            "ext": "mp4",
            "requested_formats": [
                {"url": "https://media.test/v1080.mp4", "vcodec": "avc1", "acodec": "none"},
                {"url": "https://media.test/a.m4a", "vcodec": "none", "acodec": "mp4a"},
            ],
            "formats": [
                {"url": "https://media.test/v1080.mp4", "ext": "mp4", "vcodec": "avc1", "acodec": "none", "height": 1080},
                {"url": "https://media.test/a.m4a", "ext": "m4a", "vcodec": "none", "acodec": "mp4a"},
                {
                    "url": "https://media.test/muxed360.mp4",
                    "ext": "mp4",
                    "vcodec": "avc1",
                    "acodec": "mp4a",
                    "height": 360,
                    "http_headers": {"Referer": "https://example.test/"},
                },
            ],
        }
    )
    assert split_with_muxed["ok"] is True
    assert split_with_muxed["needs_merge"] is True
    assert split_with_muxed["preview_direct_url"] == "https://media.test/muxed360.mp4"
    assert split_with_muxed["http_headers"] == {}
    assert split_with_muxed["preview_http_headers"] == {"Referer": "https://example.test/"}

    # 3. HLS primary selects progressive MP4 preview while keeping manifest in direct_url
    hls_with_prog = run_with_info(
        {
            "title": "HLS Primary",
            "http_headers": {"Authorization": "Bearer synthetic"},
            "url": "https://media.test/master.m3u8",
            "ext": "mp4",
            "protocol": "m3u8_native",
            "vcodec": "avc1",
            "acodec": "mp4a",
            "formats": [
                {"url": "https://media.test/master.m3u8", "ext": "mp4", "protocol": "m3u8_native", "vcodec": "avc1", "acodec": "mp4a", "height": 1080},
                {"url": "https://media.test/prog720.mp4", "ext": "mp4", "protocol": "https", "vcodec": "avc1", "acodec": "mp4a", "height": 720},
            ],
        }
    )
    assert hls_with_prog["ok"] is True
    assert hls_with_prog["needs_merge"] is True
    assert hls_with_prog["direct_url"] == "https://media.test/master.m3u8"
    assert hls_with_prog["preview_direct_url"] == "https://media.test/prog720.mp4"
    assert hls_with_prog["http_headers"] == {"Authorization": "Bearer synthetic"}
    assert hls_with_prog["preview_http_headers"] == {}

    # 4. Genuinely silent source keeps needs_merge=False and remains previewable
    silent = run_with_info(
        {
            "title": "Silent Clip",
            "url": "https://media.test/silent.mp4",
            "ext": "mp4",
            "protocol": "https",
            "vcodec": "avc1",
            "acodec": "none",
            "formats": [
                {"url": "https://media.test/silent.mp4", "ext": "mp4", "protocol": "https", "vcodec": "avc1", "acodec": "none", "height": 720},
            ],
        }
    )
    assert silent["ok"] is True
    assert silent["needs_merge"] is False
    assert silent["preview_direct_url"] == "https://media.test/silent.mp4"

    # 5. Real yt_dlp.YoutubeDL.process_video_result output where audio-only m4a omits acodec
    url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
    raw_split_info = {
        "id": "demo-omitted-acodec",
        "title": "Real Process Video Result Split",
        "webpage_url": url,
        "extractor": "youtube",
        "extractor_key": "Youtube",
        "formats": [
            {
                "format_id": "v1080",
                "url": "https://media.test/v1080.mp4",
                "ext": "mp4",
                "vcodec": "avc1",
                "acodec": "none",
                "height": 1080,
            },
            {
                "format_id": "a128",
                "url": "https://media.test/a128.m4a",
                "ext": "m4a",
                "vcodec": "none",
                "abr": 128,
            },
        ],
    }
    with real_ydl_cls(_ydl_opts(url)) as real_ydl:
        processed_split = real_ydl.process_video_result(raw_split_info, download=False)
    assert any(f.get("format_id") == "a128" and f.get("acodec") is None for f in processed_split["formats"])
    real_split_res = run_with_info(processed_split)
    assert real_split_res["ok"] is True
    assert real_split_res["needs_merge"] is True
    assert real_split_res["preview_direct_url"] is None

    # 6. Audio-only webm with omitted vcodec must not be chosen as preview
    webm_audio_only = run_with_info(
        {
            "title": "Split WebM Audio Omitted Vcodec",
            "url": "https://media.test/v1080.mp4",
            "ext": "mp4",
            "vcodec": "avc1",
            "acodec": "none",
            "formats": [
                {"url": "https://media.test/v1080.mp4", "ext": "mp4", "vcodec": "avc1", "acodec": "none", "height": 1080},
                {"url": "https://media.test/a128.webm", "ext": "webm", "resolution": "audio only", "abr": 128},
            ],
        }
    )
    assert webm_audio_only["ok"] is True
    assert webm_audio_only["needs_merge"] is True
    assert webm_audio_only["preview_direct_url"] is None

    # 7. requested_downloads[0] omits vcodec/acodec -> falls back to info codecs
    req_dl_fallback = run_with_info(
        {
            "title": "Requested Downloads Codec Fallback",
            "vcodec": "avc1",
            "acodec": "none",
            "requested_downloads": [
                {
                    "url": "https://media.test/v1080.mp4",
                    "ext": "mp4",
                    "protocol": "https",
                }
            ],
            "formats": [
                {"url": "https://media.test/v1080.mp4", "ext": "mp4", "vcodec": "avc1", "acodec": "none", "height": 1080},
                {"url": "https://media.test/a128.m4a", "ext": "m4a", "abr": 128},
            ],
        }
    )
    assert req_dl_fallback["ok"] is True
    assert req_dl_fallback["needs_merge"] is True
    assert req_dl_fallback["preview_direct_url"] is None

    # 8. Audio-only requested_downloads[0] with omitted vcodec marks needs_merge=True
    audio_only_req_dl = run_with_info(
        {
            "title": "Audio Only Selected",
            "requested_downloads": [
                {
                    "url": "https://media.test/a128.m4a",
                    "ext": "m4a",
                    "protocol": "https",
                }
            ],
            "formats": [
                {"url": "https://media.test/a128.m4a", "ext": "m4a"},
            ],
        }
    )
    assert audio_only_req_dl["ok"] is True
    assert audio_only_req_dl["needs_merge"] is True
    assert audio_only_req_dl["preview_direct_url"] is None

    # 9. info-only m4a (requested_downloads[0] omits vcodec/video_ext/ext/resolution) marks needs_merge=True
    info_only_m4a = run_with_info(
        {
            "title": "Info Only M4A",
            "ext": "m4a",
            "requested_downloads": [
                {
                    "url": "https://media.test/audio_only.m4a",
                    "protocol": "https",
                }
            ],
            "formats": [
                {"url": "https://media.test/audio_only.m4a", "ext": "m4a"},
            ],
        }
    )
    assert info_only_m4a["ok"] is True
    assert info_only_m4a["needs_merge"] is True
    assert info_only_m4a["preview_direct_url"] is None

    # 10. Non-merge unknown-audio MP4 primary selects higher-tier muxed MP4 preview
    unknown_audio_vs_muxed = run_with_info(
        {
            "title": "Unknown Audio vs Muxed",
            "url": "https://media.test/unknown1080.mp4",
            "ext": "mp4",
            "protocol": "https",
            "vcodec": "avc1",
            "http_headers": {"Referer": "https://direct.test/"},
            "formats": [
                {"url": "https://media.test/unknown1080.mp4", "ext": "mp4", "protocol": "https", "vcodec": "avc1", "height": 1080},
                {
                    "url": "https://media.test/muxed720.mp4",
                    "ext": "mp4",
                    "protocol": "https",
                    "vcodec": "avc1",
                    "acodec": "mp4a",
                    "height": 720,
                    "http_headers": {"Referer": "https://preview.test/"},
                },
            ],
        }
    )
    assert unknown_audio_vs_muxed["ok"] is True
    assert unknown_audio_vs_muxed["needs_merge"] is False
    assert unknown_audio_vs_muxed["direct_url"] == "https://media.test/unknown1080.mp4"
    assert unknown_audio_vs_muxed["http_headers"] == {"Referer": "https://direct.test/"}
    assert unknown_audio_vs_muxed["preview_direct_url"] == "https://media.test/muxed720.mp4"
    assert unknown_audio_vs_muxed["preview_http_headers"] == {"Referer": "https://preview.test/"}

    # 11. Non-merge FLV primary selects progressive muxed MP4 preview
    flv_vs_muxed = run_with_info(
        {
            "title": "FLV vs Muxed MP4",
            "url": "https://media.test/video1080.flv",
            "ext": "flv",
            "protocol": "https",
            "vcodec": "avc1",
            "acodec": "mp4a",
            "formats": [
                {"url": "https://media.test/video1080.flv", "ext": "flv", "protocol": "https", "vcodec": "avc1", "acodec": "mp4a", "height": 1080},
                {"url": "https://media.test/muxed720.mp4", "ext": "mp4", "protocol": "https", "vcodec": "avc1", "acodec": "mp4a", "height": 720},
            ],
        }
    )
    assert flv_vs_muxed["ok"] is True
    assert flv_vs_muxed["needs_merge"] is False
    assert flv_vs_muxed["direct_url"] == "https://media.test/video1080.flv"
    assert flv_vs_muxed["preview_direct_url"] == "https://media.test/muxed720.mp4"

    # 12. Non-merge picked URL matching direct preserves http_headers when format omits them,
    # and empty formats falls back to direct + http_headers
    same_url_hdrs = run_with_info(
        {
            "title": "Preserve Headers",
            "url": "https://media.test/prog720.mp4",
            "ext": "mp4",
            "protocol": "https",
            "vcodec": "avc1",
            "acodec": "mp4a",
            "http_headers": {"Referer": "https://keep.test/"},
            "formats": [
                {"url": "https://media.test/prog720.mp4", "ext": "mp4", "protocol": "https", "vcodec": "avc1", "acodec": "mp4a", "height": 720},
            ],
        }
    )
    assert same_url_hdrs["needs_merge"] is False
    assert same_url_hdrs["preview_direct_url"] == "https://media.test/prog720.mp4"
    assert same_url_hdrs["preview_http_headers"] == {"Referer": "https://keep.test/"}

    empty_formats = run_with_info(
        {
            "title": "Single URL",
            "url": "https://media.test/single.mp4",
            "ext": "mp4",
            "protocol": "https",
            "http_headers": {"Referer": "https://single.test/"},
            "formats": [],
        }
    )
    assert empty_formats["needs_merge"] is False
    assert empty_formats["preview_direct_url"] == "https://media.test/single.mp4"
    assert empty_formats["preview_http_headers"] == {"Referer": "https://single.test/"}

    # 13. Twitter/X HLS-audio + progressive MP4 keeps needs_merge=False and selects progressive MP4 preview
    twitter_hls_audio = run_with_info(
        {
            "title": "Twitter HLS Audio + Prog MP4",
            "url": "https://video.twimg.com/ext_tw_video/1/pu/vid/720x1280/prog.mp4",
            "ext": "mp4",
            "protocol": "https",
            "formats": [
                {
                    "format_id": "hls-audio-128000",
                    "url": "https://video.twimg.com/ext_tw_video/1/pu/pl/audio.m3u8",
                    "ext": "mp4",
                    "protocol": "m3u8_native",
                    "vcodec": "none",
                    "acodec": "mp4a.40.2",
                },
                {
                    "format_id": "http-2176",
                    "url": "https://video.twimg.com/ext_tw_video/1/pu/vid/720x1280/prog.mp4",
                    "ext": "mp4",
                    "protocol": "https",
                    "height": 720,
                },
            ],
        }
    )
    assert twitter_hls_audio["ok"] is True
    assert twitter_hls_audio["needs_merge"] is False
    assert twitter_hls_audio["preview_direct_url"] == "https://video.twimg.com/ext_tw_video/1/pu/vid/720x1280/prog.mp4"

    # 14. Omitted-vcodec muxed MP4 is selected as preview on split-audio source
    omitted_vcodec_muxed = run_with_info(
        {
            "title": "Omitted Vcodec Muxed",
            "ext": "mp4",
            "requested_formats": [
                {"url": "https://media.test/v1080.mp4", "vcodec": "avc1", "acodec": "none"},
                {"url": "https://media.test/a128.m4a", "vcodec": "none", "acodec": "mp4a"},
            ],
            "formats": [
                {"url": "https://media.test/v1080.mp4", "ext": "mp4", "vcodec": "avc1", "acodec": "none", "height": 1080},
                {"url": "https://media.test/a128.m4a", "ext": "m4a", "vcodec": "none", "acodec": "mp4a"},
                {"url": "https://media.test/muxed720.mp4", "ext": "mp4", "acodec": "mp4a", "height": 720},
            ],
        }
    )
    assert omitted_vcodec_muxed["ok"] is True
    assert omitted_vcodec_muxed["needs_merge"] is True
    assert omitted_vcodec_muxed["preview_direct_url"] == "https://media.test/muxed720.mp4"

    # 15. Progressive MP4 with audio_ext=none (omitted acodec) + HLS audio marks needs_merge=True and hides silent preview
    audio_ext_none_with_hls = run_with_info(
        {
            "title": "Silent MP4 With HLS Audio",
            "url": "https://media.test/v1080_no_audio.mp4",
            "ext": "mp4",
            "protocol": "https",
            "vcodec": "avc1",
            "audio_ext": "none",
            "formats": [
                {
                    "url": "https://media.test/v1080_no_audio.mp4",
                    "ext": "mp4",
                    "protocol": "https",
                    "vcodec": "avc1",
                    "audio_ext": "none",
                    "height": 1080,
                },
                {
                    "url": "https://media.test/audio.m3u8",
                    "ext": "mp4",
                    "protocol": "m3u8_native",
                    "vcodec": "none",
                    "acodec": "mp4a",
                },
            ],
        }
    )
    assert audio_ext_none_with_hls["ok"] is True
    assert audio_ext_none_with_hls["needs_merge"] is True
    assert audio_ext_none_with_hls["preview_direct_url"] is None

    # 16. Genuinely silent progressive MP4 with audio_ext=none (omitted acodec) stays needs_merge=False and previewable
    silent_audio_ext_none = run_with_info(
        {
            "title": "Genuinely Silent Audio Ext None",
            "url": "https://media.test/silent_audio_ext_none.mp4",
            "ext": "mp4",
            "protocol": "https",
            "vcodec": "avc1",
            "audio_ext": "none",
            "formats": [
                {
                    "url": "https://media.test/silent_audio_ext_none.mp4",
                    "ext": "mp4",
                    "protocol": "https",
                    "vcodec": "avc1",
                    "audio_ext": "none",
                    "height": 720,
                },
            ],
        }
    )
    assert silent_audio_ext_none["ok"] is True
    assert silent_audio_ext_none["needs_merge"] is False
    assert silent_audio_ext_none["preview_direct_url"] == "https://media.test/silent_audio_ext_none.mp4"

    # 17. Confirmed muxed MP4 with audio_ext=mp4 (omitted acodec) + separate progressive audio stays needs_merge=False
    confirmed_muxed_audio_ext = run_with_info(
        {
            "title": "Confirmed Muxed Audio Ext MP4",
            "url": "https://media.test/muxed720.mp4",
            "ext": "mp4",
            "protocol": "https",
            "vcodec": "avc1",
            "audio_ext": "mp4",
            "formats": [
                {
                    "url": "https://media.test/muxed720.mp4",
                    "ext": "mp4",
                    "protocol": "https",
                    "vcodec": "avc1",
                    "audio_ext": "mp4",
                    "height": 720,
                },
                {
                    "url": "https://media.test/a128.m4a",
                    "ext": "m4a",
                    "protocol": "https",
                    "vcodec": "none",
                    "acodec": "mp4a",
                },
            ],
        }
    )
    assert confirmed_muxed_audio_ext["ok"] is True
    assert confirmed_muxed_audio_ext["needs_merge"] is False
    assert confirmed_muxed_audio_ext["preview_direct_url"] == "https://media.test/muxed720.mp4"

    # 18. requested_downloads[0] omits acodec/audio_ext and falls back to top-level info audio_ext
    req_dl_audio_ext_none = run_with_info(
        {
            "title": "Req Downloads Audio Ext None Fallback",
            "vcodec": "avc1",
            "audio_ext": "none",
            "requested_downloads": [
                {
                    "url": "https://media.test/v1080_no_audio.mp4",
                    "ext": "mp4",
                    "protocol": "https",
                }
            ],
            "formats": [
                {
                    "url": "https://media.test/v1080_no_audio.mp4",
                    "ext": "mp4",
                    "protocol": "https",
                    "vcodec": "avc1",
                    "audio_ext": "none",
                    "height": 1080,
                },
                {
                    "url": "https://media.test/audio.m3u8",
                    "ext": "mp4",
                    "protocol": "m3u8_native",
                    "vcodec": "none",
                    "acodec": "mp4a",
                },
            ],
        }
    )
    assert req_dl_audio_ext_none["ok"] is True
    assert req_dl_audio_ext_none["needs_merge"] is True
    assert req_dl_audio_ext_none["preview_direct_url"] is None

    req_dl_audio_ext_mp4 = run_with_info(
        {
            "title": "Req Downloads Audio Ext MP4 Fallback",
            "vcodec": "avc1",
            "audio_ext": "mp4",
            "requested_downloads": [
                {
                    "url": "https://media.test/muxed720.mp4",
                    "ext": "mp4",
                    "protocol": "https",
                }
            ],
            "formats": [
                {
                    "url": "https://media.test/muxed720.mp4",
                    "ext": "mp4",
                    "protocol": "https",
                    "vcodec": "avc1",
                    "audio_ext": "mp4",
                    "height": 720,
                },
                {
                    "url": "https://media.test/a128.m4a",
                    "ext": "m4a",
                    "protocol": "https",
                    "vcodec": "none",
                    "acodec": "mp4a",
                },
            ],
        }
    )
    assert req_dl_audio_ext_mp4["ok"] is True
    assert req_dl_audio_ext_mp4["needs_merge"] is False
    assert req_dl_audio_ext_mp4["preview_direct_url"] == "https://media.test/muxed720.mp4"

    # 19. Conflicting metadata (valid acodec alongside audio_ext=none): positive codec confirmation wins
    conflicting_acodec_vs_audio_ext = run_with_info(
        {
            "title": "Conflicting Acodec vs Audio Ext",
            "url": "https://media.test/conflict720.mp4",
            "ext": "mp4",
            "protocol": "https",
            "vcodec": "avc1",
            "acodec": "mp4a",
            "audio_ext": "none",
            "formats": [
                {
                    "url": "https://media.test/conflict720.mp4",
                    "ext": "mp4",
                    "protocol": "https",
                    "vcodec": "avc1",
                    "acodec": "mp4a",
                    "audio_ext": "none",
                    "height": 720,
                },
                {
                    "url": "https://media.test/a128.m4a",
                    "ext": "m4a",
                    "protocol": "https",
                    "vcodec": "none",
                    "acodec": "mp4a",
                },
            ],
        }
    )
    assert conflicting_acodec_vs_audio_ext["ok"] is True
    assert conflicting_acodec_vs_audio_ext["needs_merge"] is False
    assert conflicting_acodec_vs_audio_ext["preview_direct_url"] == "https://media.test/conflict720.mp4"


@pytest.mark.usefixtures("mock_public_dns")
def test_preview_endpoint_merge_guards_and_local_fallback(monkeypatch, tmp_path: Path):
    mp4_bytes = b"\x00\x00\x00\x18ftypisom" + b"\x00" * 16
    seen_urls: list[str] = []

    def handler(req: httpx.Request) -> httpx.Response:
        seen_urls.append(str(req.url))
        return httpx.Response(
            206,
            headers={
                "Content-Type": "video/mp4",
                "Content-Range": f"bytes 0-{len(mp4_bytes) - 1}/{len(mp4_bytes)}",
                "Content-Length": str(len(mp4_bytes)),
            },
            content=mp4_bytes,
        )

    store = JobStore(download_dir=tmp_path, cookie_upload_dir=tmp_path)
    monkeypatch.setattr(preview_mod, "STORE", store)
    monkeypatch.setattr(
        preview_mod,
        "policy_async_client",
        lambda **kwargs: policy_async_client(transport=httpx.MockTransport(handler), **kwargs),
    )

    try:
        # 1. needs_merge=True with preview_direct_url=None returns 415 even if direct_url is set and preview_available is unset
        job_unmerged = store.create(
            page_url="https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            title="Unmerged",
            ext="mp4",
            filesize=None,
            thumbnail=None,
            extractor="yt-dlp",
            platform="YouTube",
            direct_url="https://media.test/video_only.mp4",
            needs_merge=True,
            extra={"preview_direct_url": None},
        )

        # 2. preview_available=False returns 415 even with a progressive direct_url
        job_disabled = store.create(
            page_url="https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            title="Disabled",
            ext="mp4",
            filesize=None,
            thumbnail=None,
            extractor="yt-dlp",
            platform="YouTube",
            direct_url="https://media.test/prog.mp4",
            needs_merge=False,
            extra={"preview_available": False, "preview_direct_url": "https://media.test/prog.mp4"},
        )

        # 3. needs_merge=True with valid muxed preview_direct_url proxies preview_direct_url (never direct_url)
        job_muxed = store.create(
            page_url="https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            title="Muxed",
            ext="mp4",
            filesize=None,
            thumbnail=None,
            extractor="yt-dlp",
            platform="YouTube",
            direct_url="https://media.test/video_only.mp4",
            needs_merge=True,
            extra={"preview_available": True, "preview_direct_url": "https://media.test/muxed360.mp4"},
        )

        # 4. needs_merge=True with local merged file on disk serves 200/206
        merged_file = tmp_path / "merged.mp4"
        merged_file.write_bytes(mp4_bytes)
        job_local = store.create(
            page_url="https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            title="Merged Local",
            ext="mp4",
            filesize=len(mp4_bytes),
            thumbnail=None,
            extractor="yt-dlp",
            platform="YouTube",
            direct_url="https://media.test/video_only.mp4",
            filepath=merged_file,
            needs_merge=True,
            extra={"preview_available": False, "preview_direct_url": None},
        )

        with TestClient(app) as client:
            r1 = client.get(f"/api/preview?job={job_unmerged.id}")
            assert r1.status_code == 415

            r2 = client.get(f"/api/preview?job={job_disabled.id}")
            assert r2.status_code == 415

            r3 = client.get(f"/api/preview?job={job_muxed.id}")
            assert r3.status_code == 200
            assert r3.content == mp4_bytes
            assert seen_urls == ["https://media.test/muxed360.mp4"]

            r4 = client.get(f"/api/preview?job={job_local.id}")
            assert r4.status_code == 200
            assert r4.content == mp4_bytes

            r4_range = client.get(f"/api/preview?job={job_local.id}", headers={"Range": "bytes=0-7"})
            assert r4_range.status_code == 206
            assert r4_range.content == mp4_bytes[:8]
    finally:
        store.close()


def test_resource_admission_rejects_instead_of_queueing():
    limiter = CapacityLimiter(1)
    lease = limiter.try_acquire()
    assert lease is not None
    assert limiter.try_acquire() is None
    lease.release()
    replacement = limiter.try_acquire()
    assert replacement is not None
    replacement.release()

    rate = SlidingWindowRateLimiter(2, window=60.0)
    assert rate.allow("client", now=100.0)
    assert rate.allow("client", now=101.0)
    assert not rate.allow("client", now=102.0)
    assert rate.allow("client", now=161.0)


def _slow_process_helper():
    time.sleep(10.0)


def test_process_timeout_terminates_worker_and_releases_slot():
    import multiprocessing

    baseline = {child.pid for child in multiprocessing.active_children()}
    worker = ProcessWork(1)

    async def scenario():
        try:
            with pytest.raises(asyncio.TimeoutError):
                await worker.run(_slow_process_helper, timeout=0.05)
            await worker.wait_reaped()
            assert worker._limiter.active == 0
        finally:
            await worker.close()
            assert not worker._reap_futures

    asyncio.run(scenario())
    assert worker._limiter.active == 0
    assert {child.pid for child in multiprocessing.active_children()} <= baseline


@pytest.mark.usefixtures("mock_public_dns")
def test_validate_result_async_enforces_media_and_url_policy(monkeypatch):
    import httpx
    from app import media_validation

    mp4_header = b"\x00\x00\x00\x18ftypisom\x00\x00\x02\x00isomiso2"

    # Patch via network helper so policy hooks (_check_async_request) still run on every request.
    real_policy_async_client = media_validation.policy_async_client

    def patched_policy_async_client(**kwargs):
        async def handler(request: httpx.Request) -> httpx.Response:
            if request.url.path == "/video.mp4":
                return httpx.Response(200, content=mp4_header, headers={"Content-Type": "video/mp4"})
            if request.url.path == "/page.html":
                return httpx.Response(200, content=b"<html>not video</html>", headers={"Content-Type": "text/html"})
            return httpx.Response(404)

        kwargs["transport"] = httpx.MockTransport(handler)
        return real_policy_async_client(**kwargs)

    monkeypatch.setattr(media_validation, "policy_async_client", patched_policy_async_client)

    async def scenario():
        ok_res = await media_validation.validate_result_async(
            {
                "ok": True,
                "extractor": "webparser",
                "direct_url": "https://media.test/video.mp4",
                "page_url": "https://www.douyin.com/video/123",
            }
        )
        assert ok_res["ok"] is True
        assert ok_res["media_verification"] == "header"
        assert ok_res["_media_checked"] is True

        html_res = await media_validation.validate_result_async(
            {
                "ok": True,
                "extractor": "webparser",
                "direct_url": "https://media.test/page.html",
                "page_url": "https://www.douyin.com/video/123",
            }
        )
        assert html_res["ok"] is False

        blocked_res = await media_validation.validate_result_async(
            {
                "ok": True,
                "extractor": "webparser",
                "direct_url": "http://127.0.0.1/internal.mp4",
                "page_url": "https://www.douyin.com/video/123",
            }
        )
        assert blocked_res["ok"] is False
        assert blocked_res.get("blocked") is True

    asyncio.run(scenario())


def test_download_budget_counts_all_selected_formats():
    budget = _DownloadBudget(max_bytes=100, max_seconds=60.0)
    budget.check({"status": "downloading", "filename": "video.part", "downloaded_bytes": 60})
    with pytest.raises(DownloadError, match="文件过大"):
        budget.check({"status": "downloading", "filename": "audio.part", "downloaded_bytes": 41})


def test_preview_ranges_are_bounded():
    from app.config import MAX_PREVIEW_BYTES

    assert _bounded_range(None) == f"bytes=0-{MAX_PREVIEW_BYTES - 1}"
    assert _bounded_range("bytes=100-") == f"bytes=100-{100 + MAX_PREVIEW_BYTES - 1}"
    assert _bounded_range(f"bytes=0-{MAX_PREVIEW_BYTES * 2}") == f"bytes=0-{MAX_PREVIEW_BYTES - 1}"
    assert _bounded_range(f"bytes=-{MAX_PREVIEW_BYTES * 2}") == f"bytes=-{MAX_PREVIEW_BYTES}"
    with pytest.raises(ValueError):
        _bounded_range("bytes=0-1,3-4")
    assert _local_range(None, 1024) == (0, 1023)
    assert _download_range(None, 1024) == (0, 1023)
    assert _download_range("bytes=100-199", 1024) == (100, 199)
    assert _download_range("bytes=-100", 1024) == (924, 1023)


@pytest.mark.usefixtures("mock_public_dns")
def test_extract_media_non_cn_needs_cookie_and_post_expand_block(monkeypatch):
    class FakeCookieEngine:
        name = "yt-dlp"
        stage = 20

        def available(self) -> bool:
            return True

        def extract(self, url: str) -> dict:
            return {"ok": False, "error": "needs cookie", "needs_cookie": True}

    monkeypatch.setattr("app.extract.get_engines", lambda: [FakeCookieEngine()])
    monkeypatch.setattr("app.extract.expand_share_url", lambda u: u)

    async def expand_inline(url: str):
        from app.extract import expand_share_url

        return expand_share_url(url)

    async def run_inline(engine, url: str, _timeout: float):
        return engine.extract(url)

    monkeypatch.setattr("app.extract._expand_share", expand_inline)
    monkeypatch.setattr("app.extract._run_engine", run_inline)
    res = asyncio.run(extract_media("https://vimeo.com/1084537"))
    assert res["ok"] is False
    assert res.get("needs_cookie") is True
    assert res.get("hint")

    # Post-expand blocklist check: short URL redirecting to Netflix must be blocked
    monkeypatch.setattr("app.extract.expand_share_url", lambda _u: "https://www.netflix.com/title/80057281")
    blocked = asyncio.run(extract_media("https://t.cn/shortlink"))
    assert blocked["ok"] is False
    assert "Netflix" in blocked["error"]

    class FakeBlockedResultEngine(FakeCookieEngine):
        def extract(self, url: str) -> dict:
            return {
                "ok": True,
                "page_url": url,
                "direct_url": "https://www.netflix.com/media/video.mp4",
                "extractor": "fake",
            }

    monkeypatch.setattr("app.extract.get_engines", lambda: [FakeBlockedResultEngine()])
    monkeypatch.setattr("app.extract.expand_share_url", lambda u: u)
    derived = asyncio.run(extract_media("https://vimeo.com/1084537"))
    assert derived["ok"] is False
    assert derived.get("blocked") is True
    assert "Netflix" in derived["error"]


def test_opaque_engine_does_not_receive_arbitrary_redirector(monkeypatch):
    called = False

    class FakeOpaqueEngine:
        name = "opaque"
        stage = 20

        def available(self) -> bool:
            return True

        def extract(self, url: str) -> dict:
            nonlocal called
            called = True
            return {"ok": False, "error": "unexpected"}

    monkeypatch.setattr("app.extract.get_engines", lambda: [FakeOpaqueEngine()])
    monkeypatch.setattr("app.extract.expand_share_url", lambda u: u)
    result = asyncio.run(extract_media("https://redirector.example/next"))
    assert result["ok"] is False
    assert called is False


@pytest.mark.usefixtures("mock_public_dns")
def test_extract_media_isolates_broken_available_and_non_dict_result(monkeypatch):
    class BrokenAvailableEngine:
        name = "broken-probe"
        stage = 20

        def available(self) -> bool:
            raise RuntimeError("probe crashed")

        def extract(self, _url: str) -> dict:
            raise AssertionError("unavailable engine must not run")

    class NonDictEngine:
        name = "non-dict"
        stage = 20

        def available(self) -> bool:
            return True

        def extract(self, _url: str):
            return "unexpected-string"

    class HealthyFallbackEngine:
        name = "healthy-fallback"
        stage = 30

        def available(self) -> bool:
            return True

        def extract(self, _url: str) -> dict:
            return {"ok": True, "extractor": "healthy-fallback", "direct_url": "https://cdn.invalid/v.mp4"}

    async def expand_inline(url: str) -> str:
        return url

    async def run_inline(engine, url: str, _timeout: float):
        return engine.extract(url)

    monkeypatch.setattr(
        "app.extract.get_engines",
        lambda: [BrokenAvailableEngine(), NonDictEngine(), HealthyFallbackEngine()],
    )
    monkeypatch.setattr("app.extract._expand_share", expand_inline)
    monkeypatch.setattr("app.extract._run_engine", run_inline)

    result = asyncio.run(extract_media("https://vimeo.com/1084537"))
    assert result["ok"] is True
    assert result["extractor"] == "healthy-fallback"


def test_job_store_ttl_cleanup_removes_files_and_cookies(tmp_path: Path):
    store = JobStore(ttl=10.0, max_jobs=2)
    video_file = tmp_path / "sample.mp4"
    video_file.write_bytes(b"fake-mp4-data")
    cookie_path = save_uploaded_cookies(b"# Netscape HTTP Cookie File\n.example.com\tTRUE\t/\tFALSE\t0\tsid\tval\n")
    assert Path(cookie_path).is_file()

    job = store.create(
        page_url="https://example.com/v/1",
        title="t1",
        ext="mp4",
        filesize=13,
        thumbnail=None,
        extractor="yt-dlp",
        platform="example.com",
        direct_url=None,
        filepath=video_file,
        created_at=time.time() - 20.0,
        extra={"uploaded_cookiefile": cookie_path},
    )
    assert store.get(job.id) is None
    assert not video_file.exists()
    assert not Path(cookie_path).exists()


def test_job_store_periodic_cleanup_preserves_live_files(tmp_path: Path):
    download_dir = tmp_path / "downloads"
    cookie_dir = download_dir / ".cookies"
    cookie_dir.mkdir(parents=True)
    orphan = download_dir / "orphan.part"
    orphan.write_bytes(b"stale")
    live = download_dir / "live.mp4"
    live.write_bytes(b"video")
    old = time.time() - 20.0
    os.utime(orphan, (old, old))
    os.utime(live, (old, old))

    store = JobStore(
        ttl=10.0,
        max_jobs=2,
        download_dir=download_dir,
        cookie_upload_dir=cookie_dir,
    )
    store.create(
        page_url="https://example.com/v/1",
        title="live",
        ext="mp4",
        filesize=5,
        thumbnail=None,
        extractor="yt-dlp",
        platform="example.com",
        direct_url=None,
        filepath=live,
    )
    assert store.cleanup_orphans(now=time.time()) == 1
    assert not orphan.exists()
    assert live.exists()
    assert store.close() == 1
    assert not live.exists()


def test_cleanup_orphans_nested_gitkeep_live_and_symlinks(tmp_path: Path):
    download_dir = tmp_path / "downloads"
    cookie_dir = download_dir / ".cookies"
    nested_dir = download_dir / "nested" / "sub"
    outside_dir = tmp_path / "outside"
    cookie_dir.mkdir(parents=True)
    nested_dir.mkdir(parents=True)
    outside_dir.mkdir(parents=True)

    now = time.time()
    old = now - 20.0
    fresh = now - 1.0

    gitkeep = download_dir / ".gitkeep"
    gitkeep.write_bytes(b"")
    os.utime(gitkeep, (old, old))

    top_orphan = download_dir / "stale.part"
    top_orphan.write_bytes(b"stale")
    os.utime(top_orphan, (old, old))

    nested_orphan = nested_dir / "nested_stale.part"
    nested_orphan.write_bytes(b"stale")
    os.utime(nested_orphan, (old, old))

    nested_fresh = nested_dir / "nested_fresh.part"
    nested_fresh.write_bytes(b"fresh")
    os.utime(nested_fresh, (fresh, fresh))

    live_video = download_dir / "live.mp4"
    live_video.write_bytes(b"video")
    os.utime(live_video, (old, old))

    live_cookie = cookie_dir / "live_cookie.txt"
    live_cookie.write_text("# Netscape HTTP Cookie File\n", encoding="utf-8")
    os.utime(live_cookie, (old, old))

    outside_file = outside_dir / "secret.txt"
    outside_file.write_bytes(b"keep")
    os.utime(outside_file, (old, old))

    outside_file_link = download_dir / "link_outside_file.txt"
    outside_file_link.symlink_to(outside_file)

    outside_dir_link = download_dir / "link_outside_dir"
    outside_dir_link.symlink_to(outside_dir, target_is_directory=True)

    internal_link = download_dir / "link_live.mp4"
    internal_link.symlink_to(live_video)

    store = JobStore(
        ttl=10.0,
        max_jobs=4,
        download_dir=download_dir,
        cookie_upload_dir=cookie_dir,
    )
    store.create(
        page_url="https://example.com/v/1",
        title="live",
        ext="mp4",
        filesize=5,
        thumbnail=None,
        extractor="yt-dlp",
        platform="example.com",
        direct_url=None,
        filepath=live_video,
        extra={"uploaded_cookiefile": str(live_cookie)},
    )

    assert store.cleanup_orphans(now=now) == 2
    assert not top_orphan.exists()
    assert not nested_orphan.exists()
    assert nested_fresh.exists()
    assert gitkeep.exists()
    assert live_video.exists()
    assert live_cookie.exists()
    assert outside_file.exists()
    assert outside_file_link.is_symlink()
    assert outside_dir_link.is_symlink()
    assert internal_link.is_symlink()


def test_lifespan_cleanup_loop_offloads_to_thread_without_blocking(monkeypatch):
    import threading
    import app.main as main_mod

    async def scenario() -> None:
        loop_thread_id = threading.get_ident()
        cleanup_threads: list[int] = []
        orphan_threads: list[int] = []
        periodic_entered = threading.Event()
        release_periodic = threading.Event()
        orphan_calls = 0

        def fake_cleanup() -> int:
            cleanup_threads.append(threading.get_ident())
            return 0

        def fake_cleanup_orphans() -> int:
            nonlocal orphan_calls
            orphan_calls += 1
            orphan_threads.append(threading.get_ident())
            if orphan_calls == 2:
                periodic_entered.set()
                release_periodic.wait(timeout=2.0)
            return 0

        monkeypatch.setattr(main_mod, "CLEANUP_INTERVAL", 0.01)
        monkeypatch.setattr(main_mod.STORE, "cleanup", fake_cleanup)
        monkeypatch.setattr(main_mod.STORE, "cleanup_orphans", fake_cleanup_orphans)
        monkeypatch.setattr(main_mod.STORE, "close", lambda: 0)

        async with main_mod._lifespan(app):
            # Wait for the periodic cleanup_loop() to enter fake_cleanup_orphans()
            deadline = time.monotonic() + 2.0
            while not periodic_entered.is_set():
                assert time.monotonic() < deadline, "cleanup_loop did not run in time"
                await asyncio.sleep(0.005)

            # Event loop must stay responsive while cleanup_orphans() is blocked in its worker thread
            ticks = 0
            for _ in range(5):
                await asyncio.sleep(0.005)
                ticks += 1
            assert ticks == 5
            assert not release_periodic.is_set()
            release_periodic.set()

        assert len(cleanup_threads) >= 2
        assert len(orphan_threads) >= 3
        assert all(tid != loop_thread_id for tid in cleanup_threads)
        assert all(tid != loop_thread_id for tid in orphan_threads)

    asyncio.run(scenario())


def test_oversized_cookie_is_rejected_before_validation(monkeypatch):
    validation_called = False

    def record_validation(_text: str) -> str | None:
        nonlocal validation_called
        validation_called = True
        return None

    monkeypatch.setattr("app.cookies.validate_netscape", record_validation)
    with pytest.raises(ValueError, match="cookies 文件过大"):
        save_uploaded_cookies(b"x" * (MAX_COOKIE_FILE_BYTES + 1))
    assert validation_called is False


def test_oversized_cookie_path_is_read_with_a_limit(tmp_path: Path):
    cookie_path = tmp_path / "oversized-cookies.txt"
    cookie_path.write_bytes(b"x" * (MAX_COOKIE_FILE_BYTES + 1))

    with pytest.raises(ValueError, match="cookies 文件过大"):
        resolve_local_path(str(cookie_path))


def test_parse_rejects_oversized_declared_body():
    with TestClient(app) as client:
        response = client.post(
            "/api/parse",
            content=b"{}",
            headers={
                "content-type": "application/json",
                "content-length": str(MAX_PARSE_BODY_BYTES + 1),
            },
        )

    assert response.status_code == 413
    assert response.json()["error"] == "请求体过大"


def test_parse_rejects_oversized_stream_without_content_length():
    def oversized_body():
        yield b"x" * (MAX_PARSE_BODY_BYTES + 1)

    with TestClient(app) as client:
        response = client.post(
            "/api/parse",
            content=oversized_body(),
            headers={"content-type": "application/json"},
        )

    assert response.status_code == 413
    assert response.json()["error"] == "请求体过大"


def test_parse_rejects_oversized_multipart_stream():
    boundary = "body-limit-boundary"

    def oversized_body():
        yield (
            f"--{boundary}\r\n"
            'Content-Disposition: form-data; name="cookies_file"; filename="cookies.txt"\r\n'
            "Content-Type: text/plain\r\n\r\n"
        ).encode()
        yield b"x" * (MAX_PARSE_BODY_BYTES + 1)

    with TestClient(app) as client:
        response = client.post(
            "/api/parse",
            content=oversized_body(),
            headers={"content-type": f"multipart/form-data; boundary={boundary}"},
        )

    assert response.status_code == 413
    assert response.json()["error"] == "请求体过大"


def test_parse_rejects_cookie_over_file_limit():
    cookie_prefix = b"# Netscape HTTP Cookie File\n"
    oversized_cookie = cookie_prefix + b"#" * (
        MAX_COOKIE_FILE_BYTES + 1 - len(cookie_prefix)
    )
    with TestClient(app) as client:
        response = client.post(
            "/api/parse",
            data={"url": "https://www.netflix.com/title/123"},
            files={"cookies_file": ("cookies.txt", oversized_cookie, "text/plain")},
        )

    assert response.status_code == 200
    assert response.json()["error"] == "cookies 文件过大"


def test_fastapi_endpoints_and_cookie_cleanup_on_fail():
    with TestClient(app) as client:
        r = client.get("/api/health")
        assert r.status_code == 200
        body = r.json()
        assert body["ok"] is True
        assert isinstance(body["engines"], list)

        cross_origin = client.post(
            "/api/parse",
            headers={"Origin": "https://attacker.example"},
            json={"url": "https://example.com/video/1"},
        )
        assert cross_origin.status_code == 403

        # Blocked platform rejected before extractors
        r2 = client.post("/api/parse", json={"url": "https://www.netflix.com/title/123"})
        assert r2.status_code == 200
        assert r2.json()["ok"] is False
        assert "Netflix" in r2.json()["error"]

        # Uploaded cookie file must be cleaned up when parse fails
        before = set(COOKIE_UPLOAD_DIR.glob("c_*.txt")) if COOKIE_UPLOAD_DIR.exists() else set()
        r3 = client.post(
            "/api/parse",
            data={"url": "https://www.netflix.com/title/123"},
            files={
                "cookies_file": (
                    "cookies.txt",
                    b"# Netscape HTTP Cookie File\n.example.com\tTRUE\t/\tFALSE\t0\tk\tv\n",
                    "text/plain",
                )
            },
        )
        assert r3.status_code == 200
        assert r3.json()["ok"] is False
        after = set(COOKIE_UPLOAD_DIR.glob("c_*.txt")) if COOKIE_UPLOAD_DIR.exists() else set()
        assert after == before


@pytest.mark.usefixtures("mock_public_dns")
def test_materialize_escapes_ytdlp_template_and_preserves_unrelated_files(
    tmp_path: Path, monkeypatch
):
    downloads_dir = tmp_path / "downloads"
    downloads_dir.mkdir()
    canary = downloads_dir / "other_job_canary.mp4"
    canary.write_bytes(b"inert-canary-media-bytes")
    gitkeep = downloads_dir / ".gitkeep"
    gitkeep.write_text("", encoding="utf-8")

    monkeypatch.setattr("app.download.DOWNLOAD_DIR", downloads_dir)
    monkeypatch.setattr("app.download.STORE", JobStore(download_dir=downloads_dir))

    job = Job(
        id="deadbeef12345678",
        page_url="https://www.youtube.com/watch?v=dQw4w9WgXcQ",
        title="[!.]%(id)s",
        ext="mp4",
        filesize=None,
        thumbnail=None,
        extractor="yt-dlp",
        platform="YouTube",
        direct_url=None,
    )

    prepared_paths: list[str] = []
    part_file = downloads_dir / "[!.]%(id)s_deadbeef.mp4.part"
    frag_file = downloads_dir / "[!.]%(id)s_deadbeef.f137.mp4"

    def fake_extract_info(self, url, download=True, **_kwargs):
        prepared = self.prepare_filename({"id": "INJECTED_MARKER", "ext": "mp4"})
        prepared_paths.append(prepared)
        part_file.write_bytes(b"partial-data")
        frag_file.write_bytes(b"fragment-data")
        raise DownloadError("simulated failure")

    monkeypatch.setattr(yt_dlp.YoutubeDL, "extract_info", fake_extract_info)

    with pytest.raises(DownloadError, match="simulated failure"):
        materialize(job)

    assert len(prepared_paths) == 1
    assert "INJECTED_MARKER" not in prepared_paths[0]
    assert Path(prepared_paths[0]) == downloads_dir / "[!.]%(id)s_deadbeef.mp4"
    assert not part_file.exists()
    assert not frag_file.exists()
    assert canary.exists()
    assert gitkeep.exists()


def test_ytdlp_download_to_handles_metachar_title_success_and_error(
    tmp_path: Path, monkeypatch
):
    downloads_dir = tmp_path / "downloads"
    downloads_dir.mkdir()
    canary = downloads_dir / "other_job_canary.mp4"
    canary.write_bytes(b"canary")
    outtmpl = str(downloads_dir / "[!.]%%(id)s_deadbeef.%(ext)s")
    expected_path = downloads_dir / "[!.]%(id)s_deadbeef.mp4"

    def fake_extract_ok(self, url, download=True, **_kwargs):
        info = {"id": "INJECTED_MARKER", "ext": "mp4"}
        prepared = Path(self.prepare_filename(info))
        prepared.write_bytes(b"video-bytes")
        return info

    monkeypatch.setattr(yt_dlp.YoutubeDL, "extract_info", fake_extract_ok)
    result = YtDlpEngine().download_to(
        "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
        outtmpl,
        max_bytes=1024,
        max_seconds=30.0,
    )
    assert result == str(expected_path)
    assert expected_path.is_file()
    assert canary.exists()

    part_file = downloads_dir / "[!.]%(id)s_deadbeef.mp4.part"

    def fake_extract_fail(self, url, download=True, **_kwargs):
        part_file.write_bytes(b"partial")
        raise DownloadError("boom")

    monkeypatch.setattr(yt_dlp.YoutubeDL, "extract_info", fake_extract_fail)
    with pytest.raises(DownloadError, match="boom"):
        YtDlpEngine().download_to(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            outtmpl,
            max_bytes=1024,
            max_seconds=30.0,
        )
    assert not part_file.exists()
    assert not expected_path.exists()
    assert canary.exists()


def test_cleanup_download_artifacts_uses_literal_prefix(tmp_path: Path):
    canary = tmp_path / "other_job_canary.mp4"
    canary.write_bytes(b"canary")
    gitkeep = tmp_path / ".gitkeep"
    gitkeep.write_text("", encoding="utf-8")
    similar_other = tmp_path / "[!.]%(id)s_deadbeef_other.mp4"
    similar_other.write_bytes(b"other-job")
    own_part = tmp_path / "[!.]%(id)s_deadbeef.mp4.part"
    own_part.write_bytes(b"part")
    own_frag = tmp_path / "[!.]%(id)s_deadbeef.f140.m4a"
    own_frag.write_bytes(b"frag")
    pct_part = tmp_path / "100%_clip_deadbeef.mp4.part"
    pct_part.write_bytes(b"pct")

    _cleanup_download_artifacts(str(tmp_path / "[!.]%%(id)s_deadbeef.%(ext)s"))
    assert not own_part.exists()
    assert not own_frag.exists()
    assert canary.exists()
    assert gitkeep.exists()
    assert similar_other.exists()
    assert pct_part.exists()

    _cleanup_download_artifacts(str(tmp_path / "100%%_clip_deadbeef.%(ext)s"))
    assert not pct_part.exists()
    assert canary.exists()

    # Unescaped leading template token produces empty prefix and deletes nothing.
    _cleanup_download_artifacts(str(tmp_path / "%(id)s.%(ext)s"))
    assert canary.exists()
    assert gitkeep.exists()

    # Missing directory does not raise.
    _cleanup_download_artifacts(str(tmp_path / "nonexistent" / "video_deadbeef.%(ext)s"))


def test_cleanup_stem_uses_literal_prefix(tmp_path: Path, monkeypatch):
    monkeypatch.setattr("app.download.DOWNLOAD_DIR", tmp_path)
    canary = tmp_path / "other_job_canary.mp4"
    canary.write_bytes(b"canary")
    gitkeep = tmp_path / ".gitkeep"
    gitkeep.write_text("", encoding="utf-8")
    similar_other = tmp_path / "[!.]%(id)s_deadbeef_other.mp4"
    similar_other.write_bytes(b"other")
    own_mp4 = tmp_path / "[!.]%(id)s_deadbeef.mp4"
    own_mp4.write_bytes(b"mp4")
    own_part = tmp_path / "[!.]%(id)s_deadbeef.mp4.part"
    own_part.write_bytes(b"part")

    _cleanup_stem("[!.]%(id)s_deadbeef")

    assert not own_mp4.exists()
    assert not own_part.exists()
    assert canary.exists()
    assert gitkeep.exists()
    assert similar_other.exists()


def test_parse_host_header_and_allowed_hosts_config(monkeypatch):
    assert parse_host_header("127.0.0.1") == "127.0.0.1"
    assert parse_host_header("127.0.0.1:8787") == "127.0.0.1"
    assert parse_host_header("LOCALHOST:8787") == "localhost"
    assert parse_host_header("[::1]") == "::1"
    assert parse_host_header("[::1]:8787") == "::1"
    assert parse_host_header("[0:0:0:0:0:0:0:1]:8787") == "::1"

    for bad in (
        None,
        "",
        "   ",
        "[::1]invalid:8787",
        "127.0.0.1:",
        "127.0.0.1:abc",
        "127.0.0.1:99999",
        "127.0.0.1:0",
        "::1",
        "127.0.0.1@attacker.example",
        "127.0.0.1/path",
        "127.0.0.1 evil.example",
        "*",
        "*.localhost",
    ):
        assert parse_host_header(bad) is None, f"expected {bad!r} to be rejected"

    monkeypatch.delenv("PYTEST_CURRENT_TEST", raising=False)
    monkeypatch.delenv("VIDEO_EXTRACTOR_HOST", raising=False)
    monkeypatch.delenv("VIDEO_EXTRACTOR_ALLOWED_HOSTS", raising=False)
    default_hosts = get_allowed_hosts()
    assert default_hosts == frozenset({"127.0.0.1", "localhost", "::1"})
    assert "testserver" not in default_hosts

    monkeypatch.setenv("VIDEO_EXTRACTOR_HOST", "0.0.0.0")
    assert get_allowed_hosts() == frozenset({"127.0.0.1", "localhost", "::1"})

    monkeypatch.setenv("VIDEO_EXTRACTOR_HOST", "::")
    assert get_allowed_hosts() == frozenset({"127.0.0.1", "localhost", "::1"})

    monkeypatch.setenv("VIDEO_EXTRACTOR_HOST", "192.168.1.50")
    monkeypatch.setenv("VIDEO_EXTRACTOR_ALLOWED_HOSTS", "nas.local, *, [fd00::1]:8787, 10.0.0.5")
    assert get_allowed_hosts() == frozenset(
        {"127.0.0.1", "localhost", "::1", "192.168.1.50", "nas.local", "fd00::1", "10.0.0.5"}
    )


def test_dns_rebinding_matching_host_and_origin_rejected(monkeypatch):
    called = False

    async def fail_if_called(*_args, **_kwargs):
        nonlocal called
        called = True
        raise AssertionError("_parse_core must not be called for disallowed Host")

    monkeypatch.setattr("app.main._parse_core", fail_if_called)

    with TestClient(app, base_url="http://127.0.0.1:8787") as client:
        resp = client.post(
            "/api/parse",
            headers={
                "Host": "rebind-canary.example:8787",
                "Origin": "http://rebind-canary.example:8787",
            },
            json={"url": "https://www.netflix.com/title/123"},
        )
        assert resp.status_code in (400, 403)
        assert resp.json()["ok"] is False
        assert called is False

        health_resp = client.get(
            "/api/health",
            headers={"Host": "rebind-canary.example:8787"},
        )
        assert health_resp.status_code == 400

    # Defense-in-depth: _CrossOriginWorkMiddleware itself must not trust non-allowlisted Host
    scope = {
        "type": "http",
        "asgi": {"version": "3.0"},
        "http_version": "1.1",
        "method": "POST",
        "scheme": "http",
        "path": "/api/parse",
        "raw_path": b"/api/parse",
        "query_string": b"",
        "headers": [
            (b"host", b"rebind-canary.example:8787"),
            (b"origin", b"http://rebind-canary.example:8787"),
        ],
    }
    direct_called = False
    sent_messages: list[dict] = []

    async def next_app(_scope, _receive, _send):
        nonlocal direct_called
        direct_called = True
        raise AssertionError("wrapped app must not run")

    async def receive():
        return {"type": "http.request", "body": b"", "more_body": False}

    async def send(message):
        sent_messages.append(message)

    middleware = _CrossOriginWorkMiddleware(next_app)
    asyncio.run(middleware(scope, receive, send))
    start_msg = next(msg for msg in sent_messages if msg["type"] == "http.response.start")
    body_bytes = b"".join(
        msg.get("body", b"") for msg in sent_messages if msg["type"] == "http.response.body"
    )
    assert start_msg["status"] == 403
    assert json.loads(body_bytes) == {"ok": False, "error": "不允许跨站提交任务"}
    assert direct_called is False


def test_no_base_http_middleware_and_middleware_order():
    from starlette.middleware.base import BaseHTTPMiddleware

    middleware_classes = [m.cls for m in app.user_middleware]
    assert BaseHTTPMiddleware not in middleware_classes
    assert [cls.__name__ for cls in middleware_classes] == [
        "_SecurityHeadersMiddleware",
        "_TrustedHostMiddleware",
        "_CrossOriginWorkMiddleware",
        "CORSMiddleware",
        "_ParseBodyLimitMiddleware",
    ]


def test_cross_origin_work_middleware_edge_cases():
    async def run_middleware(scope: dict) -> tuple[bool, int | None, bytes]:
        forwarded = False
        status: int | None = None
        body_parts: list[bytes] = []

        async def next_app(_scope, _receive, _send):
            nonlocal forwarded
            forwarded = True

        async def receive():
            return {"type": "http.request", "body": b"", "more_body": False}

        async def send(message):
            nonlocal status
            if message["type"] == "http.response.start":
                status = message["status"]
            elif message["type"] == "http.response.body":
                body_parts.append(message.get("body", b""))

        await _CrossOriginWorkMiddleware(next_app)(scope, receive, send)
        return forwarded, status, b"".join(body_parts)

    # Non-HTTP scopes must pass straight through without header inspection
    for scope_type in ("lifespan", "websocket"):
        forwarded, status, _ = asyncio.run(run_middleware({"type": scope_type, "path": "/api/parse"}))
        assert forwarded is True
        assert status is None

    # Missing scheme defaults to "http" when computing same_origin
    forwarded, status, _ = asyncio.run(
        run_middleware(
            {
                "type": "http",
                "method": "POST",
                "path": "/api/parse",
                "headers": [
                    (b"host", b"localhost:9999"),
                    (b"origin", b"http://localhost:9999"),
                ],
            }
        )
    )
    assert forwarded is True
    assert status is None


def test_sec_fetch_site_cross_site_rejected_without_origin():
    with TestClient(app, base_url="http://127.0.0.1:8787") as client:
        dl_resp = client.get(
            "/api/download?job=12345678",
            headers={"Host": "127.0.0.1:8787", "Sec-Fetch-Site": "cross-site"},
        )
        assert dl_resp.status_code == 403
        assert dl_resp.json() == {"ok": False, "error": "不允许跨站提交任务"}

        prepare_resp = client.post(
            "/api/download/prepare",
            headers={"Host": "127.0.0.1:8787", "Sec-Fetch-Site": "cross-site"},
            json={"job": "12345678"},
        )
        assert prepare_resp.status_code == 403
        assert prepare_resp.json() == {"ok": False, "error": "不允许跨站提交任务"}

        preview_resp = client.get(
            "/api/preview?job=12345678",
            headers={"Host": "127.0.0.1:8787", "Sec-Fetch-Site": "cross-site"},
        )
        assert preview_resp.status_code == 403
        assert preview_resp.json() == {"ok": False, "error": "不允许跨站提交任务"}

        parse_resp = client.post(
            "/api/parse",
            headers={"Host": "127.0.0.1:8787", "Sec-Fetch-Site": "cross-site"},
            json={"url": "https://www.netflix.com/title/123"},
        )
        assert parse_resp.status_code == 403
        assert parse_resp.json() == {"ok": False, "error": "不允许跨站提交任务"}

        # Also verify untrusted Origin is rejected across all four guarded paths
        for method, url, kwargs in (
            ("POST", "/api/parse", {"json": {"url": "https://www.netflix.com/title/123"}}),
            ("GET", "/api/download?job=12345678", {}),
            ("POST", "/api/download/prepare", {"json": {"job": "12345678"}}),
            ("GET", "/api/preview?job=12345678", {}),
        ):
            resp = client.request(
                method,
                url,
                headers={"Host": "127.0.0.1:8787", "Origin": "https://evil.example"},
                **kwargs,
            )
            assert resp.status_code == 403, f"expected 403 for {method} {url}"
            assert resp.json() == {"ok": False, "error": "不允许跨站提交任务"}


def test_valid_loopback_and_configured_hosts_allowed(monkeypatch):
    with TestClient(app, base_url="http://127.0.0.1:8787") as client:
        for host, origin, extra in (
            ("127.0.0.1:8787", "http://127.0.0.1:8787", {"Sec-Fetch-Site": "same-origin"}),
            ("localhost:9999", "http://localhost:9999", {"Sec-Fetch-Site": "same-origin"}),
            ("[::1]:8787", "http://[::1]:8787", {}),
            ("127.0.0.1:8787", None, {}),
        ):
            headers = {"Host": host, **extra}
            if origin is not None:
                headers["Origin"] = origin
            resp = client.post(
                "/api/parse",
                headers=headers,
                json={"url": "https://www.netflix.com/title/123"},
            )
            assert resp.status_code == 200, f"failed for host={host}, origin={origin}"
            assert "Netflix" in resp.json()["error"]

        monkeypatch.setenv("VIDEO_EXTRACTOR_ALLOWED_HOSTS", "lan-box.local")
        lan_ok = client.post(
            "/api/parse",
            headers={
                "Host": "lan-box.local:8787",
                "Origin": "http://lan-box.local:8787",
                "Sec-Fetch-Site": "same-origin",
            },
            json={"url": "https://www.netflix.com/title/123"},
        )
        assert lan_ok.status_code == 200

        monkeypatch.setenv("VIDEO_EXTRACTOR_HOST", "0.0.0.0")
        monkeypatch.delenv("VIDEO_EXTRACTOR_ALLOWED_HOSTS", raising=False)
        wildcard_reject = client.post(
            "/api/parse",
            headers={
                "Host": "attacker.example:8787",
                "Origin": "http://attacker.example:8787",
            },
            json={"url": "https://www.netflix.com/title/123"},
        )
        assert wildcard_reject.status_code == 400


def test_duplicate_or_missing_host_header_rejected():
    async def run_asgi(headers: list[tuple[bytes, bytes]]) -> int:
        status_code = 0

        async def receive():
            return {"type": "http.request", "body": b"", "more_body": False}

        async def send(message):
            nonlocal status_code
            if message["type"] == "http.response.start":
                status_code = message["status"]

        scope = {
            "type": "http",
            "asgi": {"version": "3.0"},
            "http_version": "1.1",
            "method": "GET",
            "scheme": "http",
            "path": "/api/health",
            "raw_path": b"/api/health",
            "query_string": b"",
            "headers": headers,
        }
        await app(scope, receive, send)
        return status_code

    assert asyncio.run(run_asgi([])) == 400
    assert (
        asyncio.run(
            run_asgi([(b"host", b"127.0.0.1:8787"), (b"host", b"attacker.example:8787")])
        )
        == 400
    )
