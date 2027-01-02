"""Regression fixtures use synthetic media and in-memory transports only."""

import asyncio
import json

import httpx
import pytest

from app import download, media_validation
from app.cookies import CookieOpts, cookie_scope, current
from app.engines import douyin_browser, sharepage, webparser, youget, ytdlp
from app.media_content import media_kind
from app.network import policy_client
from app.util import looks_like_login_error


pytestmark = pytest.mark.usefixtures("mock_public_dns")

MP4 = b"\x00\x00\x00\x18ftypisom" + b"\x00" * 12


@pytest.mark.parametrize("prefix,content_type,expected", [
    (MP4, "video/mp4", "mp4"),
    (MP4, "application/octet-stream", "mp4"),
    (b"<html>Forbidden</html>", "video/mp4", None),
    (b'{"error":"not a video"}', "video/mp4", None),
    (b"", "video/mp4", None),
    (b"\x00\x00\x00\x18stypmsdh" + b"\x00" * 12, "video/mp4", None),
    (b"#EXTM3U\n#EXT-X-VERSION:3\n", "application/octet-stream", "hls"),
    (b'<?xml version="1.0"?>\n<MPD xmlns="urn:mpeg:dash:schema:mpd:2011">', "application/dash+xml", "dash"),
    (b"\x1aE\xdf\xa3xxxx", "video/webm", "webm"),
])
def test_actual_content_required(prefix, content_type, expected):
    assert media_kind(prefix, content_type) == expected


def install_transport(monkeypatch, handler, module=media_validation):
    if module is media_validation:
        media_validation.close_probe_client()
    monkeypatch.setattr(module, "policy_client", lambda **kwargs: policy_client(transport=httpx.MockTransport(handler), **kwargs))


def result(**extra):
    return {"ok": True, "extractor": "share-page", "direct_url": "https://media.test/video.mp4", "page_url": "https://www.douyin.com/video/7321000000000000001", **extra}


@pytest.mark.parametrize("status,body,kind", [(403, b"Forbidden", "video/mp4"), (200, b"<html>login</html>", "video/mp4"), (206, MP4, "video/mp4")])
def test_inaccessible_or_false_media_is_not_a_success(monkeypatch, status, body, kind):
    # 206 deliberately has no matching Content-Range.
    install_transport(monkeypatch, lambda request: httpx.Response(status, headers={"Content-Type": kind}, content=body))
    with cookie_scope(CookieOpts()):
        assert media_validation.validate_result(result())["ok"] is False


def test_valid_media_and_hidden_manifest_are_distinguished(monkeypatch):
    install_transport(monkeypatch, lambda request: httpx.Response(206, headers={"Content-Range": "bytes 0-23/24", "Content-Type": "video/mp4"}, content=MP4))
    with cookie_scope(CookieOpts()):
        checked = media_validation.validate_result(result())
    assert checked["ok"] and checked["media_verification"] == "header"
    install_transport(monkeypatch, lambda request: httpx.Response(200, content=b"#EXTM3U\n#EXT-X-VERSION:3\n"))
    with cookie_scope(CookieOpts()):
        checked = media_validation.validate_result(result())
    assert checked["needs_merge"] and checked["ext"] == "m3u8"
    assert checked["media_verification"] == "manifest" and checked["preview_available"] is False


def test_merge_metadata_survives_but_failed_preview_is_not_advertised(monkeypatch):
    install_transport(monkeypatch, lambda request: httpx.Response(403, content=b"Forbidden"))
    with cookie_scope(CookieOpts()):
        checked = media_validation.validate_result(result(extractor="yt-dlp", direct_url=None, preview_direct_url="https://media.test/preview.mp4", needs_merge=True))
    assert checked["ok"] is True
    assert checked["media_verification"] == "preview_unavailable"
    assert checked["preview_available"] is False and checked["preview_direct_url"] is None
    assert "403" in checked["media_warning"]


@pytest.mark.parametrize("extractor", ["yt-dlp", "you-get"])
def test_merge_metadata_without_preview_url_does_not_probe_direct_url(monkeypatch, extractor):
    probed = []

    def fail_if_probed(request):
        probed.append(str(request.url))
        return httpx.Response(200, content=MP4)

    install_transport(monkeypatch, fail_if_probed)
    with cookie_scope(CookieOpts()):
        checked = media_validation.validate_result(
            result(
                extractor=extractor,
                direct_url="https://media.test/video_only.mp4",
                preview_direct_url=None,
                needs_merge=True,
            )
        )
    assert probed == []
    assert checked["ok"] is True
    assert checked["media_verification"] == "requires_merge"
    assert checked["preview_available"] is False
    assert checked["preview_direct_url"] is None
    assert checked.get("media_warning")


def test_ytdlp_streaming_primary_selects_and_validates_progressive_preview(monkeypatch):
    def run_extract_and_validate(info: dict, handler):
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

        monkeypatch.setattr(ytdlp.yt_dlp, "YoutubeDL", FakeYdl)
        install_transport(monkeypatch, handler)
        with cookie_scope(CookieOpts()):
            extracted = ytdlp.YtDlpEngine().extract("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
            return media_validation.validate_result(extracted)

    # 1. 1080p m3u8_native primary + 720p progressive MP4 -> probes 720p MP4, preview_available=True
    probed = []

    def mp4_handler(request):
        probed.append(str(request.url))
        return httpx.Response(206, headers={"Content-Range": f"bytes 0-{len(MP4) - 1}/{len(MP4)}", "Content-Type": "video/mp4"}, content=MP4)

    checked_hls = run_extract_and_validate(
        {
            "title": "HLS + MP4",
            "url": "https://media.test/master.m3u8",
            "ext": "mp4",
            "protocol": "m3u8_native",
            "vcodec": "avc1",
            "acodec": "mp4a",
            "formats": [
                {"url": "https://media.test/master.m3u8", "ext": "mp4", "protocol": "m3u8_native", "vcodec": "avc1", "acodec": "mp4a", "height": 1080},
                {"url": "https://media.test/prog720.mp4", "ext": "mp4", "protocol": "https", "vcodec": "avc1", "acodec": "mp4a", "height": 720},
            ],
        },
        mp4_handler,
    )
    assert probed == ["https://media.test/prog720.mp4"]
    assert checked_hls["ok"] is True
    assert checked_hls["direct_url"] == "https://media.test/master.m3u8"
    assert checked_hls["preview_direct_url"] == "https://media.test/prog720.mp4"
    assert checked_hls["media_verification"] == "header"
    assert checked_hls["preview_available"] is True

    # 2. Manifest-only HLS/DASH with no progressive fallback -> preview_direct_url=None, requires_merge
    probed.clear()
    checked_manifest_only = run_extract_and_validate(
        {
            "title": "DASH Only",
            "url": "https://media.test/manifest.mpd",
            "ext": "mpd",
            "protocol": "https",
            "vcodec": "avc1",
            "acodec": "mp4a",
            "formats": [
                {"url": "https://media.test/manifest.mpd", "ext": "mpd", "protocol": "https", "vcodec": "avc1", "acodec": "mp4a", "height": 1080},
            ],
        },
        mp4_handler,
    )
    assert probed == []
    assert checked_manifest_only["ok"] is True
    assert checked_manifest_only["needs_merge"] is True
    assert checked_manifest_only["preview_direct_url"] is None
    assert checked_manifest_only["media_verification"] == "requires_merge"
    assert checked_manifest_only["preview_available"] is False

    # 3. Normal progressive MP4 primary keeps needs_merge=False and validates direct_url
    probed.clear()
    checked_prog = run_extract_and_validate(
        {
            "title": "Progressive",
            "url": "https://media.test/direct.mp4",
            "ext": "mp4",
            "protocol": "https",
            "vcodec": "avc1",
            "acodec": "mp4a",
            "formats": [
                {"url": "https://media.test/direct.mp4", "ext": "mp4", "protocol": "https", "vcodec": "avc1", "acodec": "mp4a", "height": 720},
            ],
        },
        mp4_handler,
    )
    assert probed == ["https://media.test/direct.mp4"]
    assert checked_prog["ok"] is True
    assert checked_prog["needs_merge"] is False
    assert checked_prog["media_verification"] == "header"
    assert checked_prog["preview_available"] is True


def test_non_merge_distinct_preview_validation_and_fallbacks(monkeypatch):
    flv_bytes = b"FLV\x01\x05\x00\x00\x00\x09" + b"\x00" * 16

    # 1. Valid distinct preview probes both direct_url and preview_direct_url with their own headers
    seen: list[tuple[str, str | None]] = []

    def valid_handler(request: httpx.Request) -> httpx.Response:
        seen.append((str(request.url), request.headers.get("X-Probe-Role")))
        if str(request.url).endswith(".flv"):
            return httpx.Response(206, headers={"Content-Range": f"bytes 0-{len(flv_bytes) - 1}/{len(flv_bytes)}", "Content-Type": "video/x-flv"}, content=flv_bytes)
        return httpx.Response(206, headers={"Content-Range": f"bytes 0-{len(MP4) - 1}/{len(MP4)}", "Content-Type": "video/mp4"}, content=MP4)

    install_transport(monkeypatch, valid_handler)
    with cookie_scope(CookieOpts()):
        checked = media_validation.validate_result(
            result(
                extractor="yt-dlp",
                ext="flv",
                needs_merge=False,
                direct_url="https://media.test/video.flv",
                http_headers={"X-Probe-Role": "direct"},
                preview_direct_url="https://media.test/muxed.mp4",
                preview_http_headers={"X-Probe-Role": "preview"},
            )
        )
    assert len(seen) == 2
    assert set(seen) == {
        ("https://media.test/video.flv", "direct"),
        ("https://media.test/muxed.mp4", "preview"),
    }
    assert checked["ok"] is True
    assert checked["needs_merge"] is False
    assert checked["direct_url"] == "https://media.test/video.flv"
    assert checked["preview_direct_url"] == "https://media.test/muxed.mp4"
    assert checked["preview_available"] is True
    assert checked["media_verification"] == "header"
    assert not checked.get("media_warning")

    # 2. HTTP error on distinct preview keeps valid direct download but clears preview and sets media_warning
    def failed_preview_handler(request: httpx.Request) -> httpx.Response:
        if str(request.url).endswith("video.mp4"):
            return httpx.Response(206, headers={"Content-Range": f"bytes 0-{len(MP4) - 1}/{len(MP4)}", "Content-Type": "video/mp4"}, content=MP4)
        return httpx.Response(403, content=b"Forbidden")

    install_transport(monkeypatch, failed_preview_handler)
    with cookie_scope(CookieOpts()):
        failed = media_validation.validate_result(
            result(
                extractor="yt-dlp",
                needs_merge=False,
                direct_url="https://media.test/video.mp4",
                preview_direct_url="https://media.test/preview_403.mp4",
                preview_http_headers={"Referer": "https://preview.test/"},
            )
        )
    assert failed["ok"] is True
    assert failed["needs_merge"] is False
    assert failed["direct_url"] == "https://media.test/video.mp4"
    assert failed["preview_direct_url"] is None
    assert failed["preview_available"] is False
    assert "403" in failed["media_warning"]

    # 3. Manifest returned on distinct preview keeps valid direct download but clears preview and sets media_warning
    def manifest_preview_handler(request: httpx.Request) -> httpx.Response:
        if str(request.url).endswith("video.mp4"):
            return httpx.Response(206, headers={"Content-Range": f"bytes 0-{len(MP4) - 1}/{len(MP4)}", "Content-Type": "video/mp4"}, content=MP4)
        return httpx.Response(200, content=b"#EXTM3U\n#EXT-X-VERSION:3\n")

    install_transport(monkeypatch, manifest_preview_handler)
    with cookie_scope(CookieOpts()):
        manifest_preview = media_validation.validate_result(
            result(
                extractor="yt-dlp",
                needs_merge=False,
                direct_url="https://media.test/video.mp4",
                preview_direct_url="https://media.test/hidden_hls.mp4",
            )
        )
    assert manifest_preview["ok"] is True
    assert manifest_preview["direct_url"] == "https://media.test/video.mp4"
    assert manifest_preview["preview_direct_url"] is None
    assert manifest_preview["preview_available"] is False
    assert manifest_preview.get("media_warning")

    # 4. BlockedUrlError during distinct preview probe rejects result with blocked=True
    def blocked_preview_handler(request: httpx.Request) -> httpx.Response:
        if str(request.url).endswith("video.mp4"):
            return httpx.Response(206, headers={"Content-Range": f"bytes 0-{len(MP4) - 1}/{len(MP4)}", "Content-Type": "video/mp4"}, content=MP4)
        return httpx.Response(302, headers={"Location": "https://www.netflix.com/title/1"})

    install_transport(monkeypatch, blocked_preview_handler)
    with cookie_scope(CookieOpts()):
        blocked = media_validation.validate_result(
            result(
                extractor="yt-dlp",
                needs_merge=False,
                direct_url="https://media.test/video.mp4",
                preview_direct_url="https://media.test/redirect_blocked.mp4",
            )
        )
    assert blocked["ok"] is False
    assert blocked.get("blocked") is True


def test_youget_rejects_m4a_and_gates_multipart_streams(monkeypatch):
    # Larger m4a audio stream must not beat smaller mp4 video stream
    streams = {
        "audio": {"container": "m4a", "size": 5000, "src": ["https://media.test/audio.m4a"]},
        "video": {"container": "mp4", "size": 1000, "src": ["https://media.test/video.mp4"]},
    }
    picked = youget._pick_stream(streams)
    assert picked is not None
    assert picked["container"] == "mp4"
    assert youget._pick_stream({"audio": streams["audio"]}) is None

    # Multi-part you-get stream sets direct_url=None, needs_merge=True, preview_available=False
    payload = {
        "title": "MultiPart",
        "site": "Bilibili",
        "streams": {
            "hd": {
                "container": "mp4",
                "size": 2000,
                "src": ["https://media.test/part1.mp4", "https://media.test/part2.mp4"],
            }
        },
    }

    class FakeProc:
        stdout = json.dumps(payload)
        stderr = ""

    monkeypatch.setattr(youget.subprocess, "run", lambda *a, **kw: FakeProc())
    extracted = youget.YouGetEngine().extract("https://www.bilibili.com/video/BV1xx411c7mD")
    assert extracted["ok"] is True
    assert extracted["direct_url"] is None
    assert extracted["needs_merge"] is True
    assert extracted["preview_available"] is False


def test_sharepage_adaptation_sets_reject_split_dash_and_keep_muxed_kuaishou():
    # Split video + audio DASH sets must return None
    split_sets = [
        {
            "contentType": "video",
            "mimeType": "video/mp4",
            "representation": [{"url": "https://media.test/v_only.mp4", "maxBitrate": 2000}],
        },
        {
            "contentType": "audio",
            "mimeType": "audio/mp4",
            "representation": [{"url": "https://media.test/a_only.m4a", "maxBitrate": 128}],
        },
    ]
    assert sharepage._url_from_adaptation_sets(split_sets) is None

    # Split sets detected via representation mimeType alone
    split_rep_sets = [
        {"representation": [{"mimeType": "video/mp4", "url": "https://media.test/v_only.mp4", "maxBitrate": 2000}]},
        {"representation": [{"mimeType": "audio/mp4", "url": "https://media.test/a_only.m4a", "maxBitrate": 128}]},
    ]
    assert sharepage._url_from_adaptation_sets(split_rep_sets) is None

    # Audio-only adaptation set returns None
    audio_only = [
        {"contentType": "audio", "representation": [{"url": "https://media.test/a_only.m4a", "maxBitrate": 128}]},
    ]
    assert sharepage._url_from_adaptation_sets(audio_only) is None

    # Classic Kuaishou muxed set without contentType/mimeType still picks highest bitrate
    kuaishou_muxed = [
        {
            "representation": [
                {"url": "https://media.test/720.mp4", "maxBitrate": 1000},
                {"url": "https://media.test/1080.mp4", "maxBitrate": 2500},
            ]
        }
    ]
    assert sharepage._url_from_adaptation_sets(kuaishou_muxed) == "https://media.test/1080.mp4"


def test_browser_cookie_metadata_uses_yt_dlp_download_not_unscoped_cookie_probe(monkeypatch):
    install_transport(monkeypatch, lambda request: httpx.Response(403, content=b"Forbidden"))
    with cookie_scope(CookieOpts(cookies_from_browser="chrome")):
        checked = media_validation.validate_result(result(extractor="yt-dlp", needs_merge=False))
    assert checked["ok"] and checked["needs_merge"]
    assert checked["direct_url"] is None and checked["preview_available"] is False


def test_probe_preserves_cookie_scope_on_same_host_path_redirect(monkeypatch, tmp_path):
    cookies = tmp_path / "synthetic.txt"
    cookies.write_text("# Netscape HTTP Cookie File\nmedia.test\tFALSE\t/private\tTRUE\t4102444800\tsid\tfake-secret\n")
    seen = []

    def handler(request):
        seen.append(request.headers.get("Cookie"))
        if len(seen) == 1:
            return httpx.Response(302, headers={"Location": "https://media.test/public/video.mp4"})
        return httpx.Response(200, content=MP4)

    install_transport(monkeypatch, handler)
    with cookie_scope(CookieOpts(cookiefile=str(cookies))):
        checked = media_validation.validate_result(result(direct_url="https://media.test/private/video.mp4", http_headers={"Cookie": "unscoped=fake"}))
    assert checked["ok"]
    assert seen == ["sid=fake-secret", None]


def test_media_probe_is_bounded_even_when_server_ignores_range(monkeypatch):
    class Stream(httpx.SyncByteStream):
        produced = 0

        def __iter__(self):
            self.produced += 1024
            yield MP4 + b"\x00" * (1024 - len(MP4))
            for _ in range(100):
                self.produced += 1024
                yield b"\x00" * 1024

    stream = Stream()
    install_transport(monkeypatch, lambda request: httpx.Response(200, stream=stream))
    with cookie_scope(CookieOpts()):
        assert media_validation.validate_result(result())["ok"]
    assert stream.produced == 4096


def test_target_douyin_item_is_selected_before_recommendations():
    def item(aid, name):
        return {"aweme_id": aid, "desc": name, "video": {"play_addr": {"url_list": [f"https://media.test/{name}.mp4"]}}}
    payload = {"recommendations": [item("7321000000000000002", "wrong")], "loaderData": {"detail": {"item_list": [item("7321000000000000001", "right")]}}}
    html = f"<script>window._ROUTER_DATA = {json.dumps(payload)};</script>"
    parsed = sharepage._parse_douyin_html("https://www.douyin.com/video/7321000000000000001", html)
    assert parsed["title"] == "right"
    assert parsed["direct_url"].endswith("/right.mp4")
    assert sharepage._parse_douyin_html("https://www.douyin.com/video/7321000000000000099", html) is None


def test_short_douyin_only_uses_explicit_canonical_metadata():
    target = "7321000000000000001"
    wrong = "7321000000000000002"
    html = f'<a href="https://www.douyin.com/video/{wrong}">推荐</a><meta content="https://www.douyin.com/video/{target}" property="og:url">'
    assert sharepage._douyin_canonical_id(html) == target
    assert sharepage._douyin_canonical_id(f'<a href="https://www.douyin.com/video/{wrong}">推荐</a>') is None
    assert sharepage._douyin_canonical_id(html + f'<link rel="canonical" href="https://www.douyin.com/video/{wrong}">') is None


def test_kuaishou_target_and_login_ad_regression():
    payload = {"recommendations": [{"id": "3xwrong99", "photoUrl": "https://media.test/wrong.mp4"}], "photo": {"id": "3xright99", "caption": "right", "photoUrl": "https://media.test/right.mp4"}}
    html = f"<script>window.INIT_STATE = {json.dumps(payload)};</script>"
    assert sharepage._parse_kuaishou_html("https://www.kuaishou.com/short-video/3xright99", html)["title"] == "right"
    assert sharepage._parse_kuaishou_html("https://www.kuaishou.com/short-video/3xmissing", html) is None
    assert sharepage._parse_kuaishou_html("https://www.kuaishou.com/short-video/3xright99", '<title>登录</title><video src="https://media.test/ad.mp4"></video>') is None


def test_idless_descendants_cannot_override_a_conflicting_parent():
    dy = {"wrapper": {"aweme_id": "7321000000000000002", "itemStruct": {"desc": "wrong", "video": {"play_addr": {"url_list": ["https://media.test/wrong.mp4"]}}}}}
    html = f"<script>window._ROUTER_DATA = {json.dumps(dy)};</script>"
    assert sharepage._parse_douyin_html("https://www.douyin.com/video/7321000000000000001", html) is None
    ks = {"wrapper": {"photoId": "3xwrong12", "photo": {"caption": "wrong", "photoUrl": "https://media.test/wrong.mp4"}}}
    html = f"<script>window.INIT_STATE = {json.dumps(ks)};</script>"
    assert sharepage._parse_kuaishou_html("https://www.kuaishou.com/short-video/3xright12", html) is None
    assert sharepage._parse_kuaishou_html("https://v.kuaishou.com/unresolved", html) is None


@pytest.mark.parametrize("backend", ["_try_17change", "_try_evil0ctal", "_try_yujn", "_try_tenapi"])
def test_error_http_status_is_not_overridden_by_success_json(monkeypatch, backend):
    install_transport(monkeypatch, lambda request: httpx.Response(503, json={"code": 200, "video": "https://media.test/video.mp4", "data": {"url": "https://media.test/video.mp4"}}), webparser)
    assert getattr(webparser, backend)("https://www.douyin.com/video/7321000000000000001")["ok"] is False


def test_service_error_and_login_url_are_not_video(monkeypatch):
    assert webparser._pick_generic({"title": "login", "url": "https://service.test/login"})[0] is None
    install_transport(monkeypatch, lambda request: httpx.Response(200, json={"code": 500, "video": "https://media.test/error.mp4"}), webparser)
    assert webparser._try_yujn("https://www.douyin.com/video/7321000000000000001")["ok"] is False


def test_webparser_backend_probes_keep_request_cookie_context(monkeypatch):
    seen = []
    def validate(value):
        seen.append(current().cookiefile)
        return value
    monkeypatch.setattr(media_validation, "validate_result", validate)
    monkeypatch.setattr(webparser, "_try_17change", lambda url: result())
    monkeypatch.setattr(webparser, "_try_tenapi", lambda url: result())
    with cookie_scope(CookieOpts(cookiefile="synthetic-request-cookies.txt")):
        assert webparser.WebParserEngine().extract("https://www.kuaishou.com/short-video/3xright12")["ok"]
    assert seen and set(seen) == {"synthetic-request-cookies.txt"}


def test_ytdlp_keeps_original_auth_reason(monkeypatch):
    class FakeYdl:
        def __init__(self, opts): pass
        def __enter__(self): return self
        def __exit__(self, *args): pass
        def extract_info(self, *args, **kwargs):
            raise ytdlp.yt_dlp.utils.DownloadError("Fresh cookies (not necessarily logged in) are needed")
        def build_request_director(self, *_args, **_kwargs): return None

    monkeypatch.setattr(ytdlp.yt_dlp, "YoutubeDL", FakeYdl)
    parsed = ytdlp.YtDlpEngine().extract("https://www.douyin.com/video/7321000000000000001")
    assert "not necessarily logged in" in parsed["error"]


def test_tls_or_cookie_documentation_link_is_not_an_authentication_requirement():
    assert not looks_like_login_error("This request has been blocked due to its TLS fingerprint. See security/cookies for details")
    assert not looks_like_login_error("HTTP Error 404; see documentation/security/cookies")
    assert looks_like_login_error("Fresh cookies (not necessarily logged in) are needed")


def test_browser_mime_claim_is_not_media_proof():
    assert not douyin_browser._is_mp4(200, "video/mp4", b"<html>Forbidden</html>")
    assert douyin_browser._is_mp4(206, "video/mp4", MP4)


@pytest.mark.parametrize("status,body,headers", [(200, b"<html>login</html>", {"Content-Type": "video/mp4"}), (206, MP4, {"Content-Range": "bytes 0-23/1000"}), (200, MP4, {"Content-Length": "1000"}), (200, b"#EXTM3U\n", {})])
def test_download_does_not_publish_html_manifest_or_partial_file(monkeypatch, tmp_path, status, body, headers):
    install_transport(monkeypatch, lambda request: httpx.Response(status, content=body, headers=headers), download)
    target = tmp_path / "video.mp4"
    with cookie_scope(CookieOpts()):
        assert download._http_download("https://media.test/video.mp4", target) is None
    assert not target.exists() and not target.with_suffix(".mp4.part").exists()


def test_async_distinct_preview_timeout_does_not_block_or_lose_download(monkeypatch):
    direct = "https://media.test/video.mp4"
    preview = "https://media.test/preview.mp4"
    seen = []

    async def fake_probe(url, page_url, headers):
        seen.append(url)
        if url == preview:
            raise TimeoutError
        return {"kind": "mp4"}

    def never_sync(*args):
        pytest.fail("the asynchronous validator must not block on a synchronous probe")

    monkeypatch.setattr(media_validation, "_probe_async", fake_probe)
    monkeypatch.setattr(media_validation, "_probe", never_sync)
    checked = asyncio.run(media_validation.validate_result_async(result(
        extractor="yt-dlp", needs_merge=False, direct_url=direct, preview_direct_url=preview,
        preview_http_headers={"X-Probe-Role": "preview"},
    )))
    assert seen == [direct, preview]
    assert checked["ok"] and checked["direct_url"] == direct
    assert not checked["preview_available"] and checked["preview_direct_url"] is None
    assert not checked["preview_http_headers"]


def test_async_dual_url_probes_run_concurrently_and_preserve_blocked_precedence(monkeypatch):
    from app.network import BlockedUrlError

    direct = "https://media.test/video.flv"
    preview = "https://media.test/preview.mp4"

    async def scenario():
        both_started = asyncio.Event()
        active: set[str] = set()

        async def barrier_probe(url, page_url, headers):
            active.add(url)
            if len(active) == 2:
                both_started.set()
            await asyncio.wait_for(both_started.wait(), timeout=1.0)
            if url == direct:
                return {"kind": "flv", "http_status": 206}
            return {"kind": "mp4", "http_status": 206}

        monkeypatch.setattr(media_validation, "_probe_async", barrier_probe)
        checked = await media_validation.validate_result_async(
            result(
                extractor="yt-dlp",
                ext="flv",
                needs_merge=False,
                direct_url=direct,
                preview_direct_url=preview,
            )
        )
        assert checked["ok"] is True
        assert checked["direct_url"] == direct
        assert checked["preview_direct_url"] == preview
        assert checked["preview_available"] is True
        assert checked["media_verification"] == "header"

        # Primary BlockedUrlError takes precedence when both raise BlockedUrlError.
        async def both_blocked(url, page_url, headers):
            if url == direct:
                raise BlockedUrlError("primary blocked")
            raise BlockedUrlError("preview blocked")

        monkeypatch.setattr(media_validation, "_probe_async", both_blocked)
        res_both = await media_validation.validate_result_async(
            result(extractor="yt-dlp", needs_merge=False, direct_url=direct, preview_direct_url=preview)
        )
        assert res_both == {"ok": False, "blocked": True, "error": "primary blocked"}

        # Preview BlockedUrlError still rejects even if primary succeeds.
        async def preview_blocked(url, page_url, headers):
            if url == preview:
                raise BlockedUrlError("preview blocked")
            return {"kind": "mp4", "http_status": 206}

        monkeypatch.setattr(media_validation, "_probe_async", preview_blocked)
        res_preview = await media_validation.validate_result_async(
            result(extractor="yt-dlp", needs_merge=False, direct_url=direct, preview_direct_url=preview)
        )
        assert res_preview == {"ok": False, "blocked": True, "error": "preview blocked"}

    asyncio.run(scenario())


def test_async_pooled_client_isolates_cookies_strips_cross_origin_and_offloads_cookie_io(monkeypatch, tmp_path):
    import threading
    from app.network import policy_async_client

    file_a = tmp_path / "a.txt"
    file_a.write_text("# Netscape HTTP Cookie File\nmedia.test\tFALSE\t/private\tTRUE\t4102444800\tsid\tfake-a\n")
    file_b = tmp_path / "b.txt"
    file_b.write_text("# Netscape HTTP Cookie File\nmedia.test\tFALSE\t/private\tTRUE\t4102444800\tsid\tfake-b\n")

    clients: list[httpx.AsyncClient] = []
    seen_requests: list[tuple[str, str | None, str | None, str | None]] = []

    def handler(req: httpx.Request) -> httpx.Response:
        seen_requests.append((
            str(req.url),
            req.headers.get("cookie"),
            req.headers.get("authorization"),
            req.headers.get("referer"),
        ))
        if req.url.path == "/private/start-a":
            return httpx.Response(
                302,
                headers={
                    "Location": "https://cdn.other.test/final-a.mp4",
                    "Set-Cookie": "resp=from-a; Path=/; Secure",
                },
            )
        if req.url.path == "/private/start-b":
            return httpx.Response(
                302,
                headers={"Location": "https://media.test/public/final-b.mp4"},
            )
        return httpx.Response(
            206,
            headers={"Content-Range": f"bytes 0-{len(MP4) - 1}/{len(MP4)}", "Content-Type": "video/mp4"},
            content=MP4,
        )

    def patched_policy_async_client(**kwargs):
        client = policy_async_client(transport=httpx.MockTransport(handler), **kwargs)
        clients.append(client)
        return client

    monkeypatch.setattr(media_validation, "policy_async_client", patched_policy_async_client)

    orig_jar = media_validation.httpx_cookie_jar
    jar_calls: list[tuple[str | None, threading.Thread]] = []

    def tracked_jar(opts=None, domains=None):
        jar_calls.append((opts.cookiefile if opts is not None else None, threading.current_thread()))
        return orig_jar(opts, domains)

    monkeypatch.setattr(media_validation, "httpx_cookie_jar", tracked_jar)

    async def scenario():
        loop_thread = threading.current_thread()

        with cookie_scope(CookieOpts(cookiefile=str(file_a))):
            res_a = await media_validation.validate_result_async(
                result(
                    direct_url="https://media.test/private/start-a",
                    http_headers={
                        "Cookie": "unscoped=must-not-leak",
                        "Authorization": "Bearer secret-token",
                        "Referer": "https://media.test/private/watch?token=123",
                    },
                )
            )
        assert res_a["ok"] is True

        with cookie_scope(CookieOpts(cookiefile=str(file_b))):
            res_b = await media_validation.validate_result_async(
                result(direct_url="https://media.test/private/start-b")
            )
        assert res_b["ok"] is True

        with cookie_scope(CookieOpts()):
            res_none = await media_validation.validate_result_async(
                result(direct_url="https://media.test/public/final-none.mp4")
            )
        assert res_none["ok"] is True

        # Shared pooled client reused across all probes and stores zero cookies.
        assert len(clients) == 1
        assert not clients[0].is_closed
        assert len(clients[0].cookies) == 0

        # Cookie file loads ran off the event loop thread; empty cookiefile ran without disk I/O.
        file_loads = [t for path, t in jar_calls if path is not None]
        empty_loads = [t for path, t in jar_calls if path is None]
        assert len(file_loads) == 2 and all(t is not loop_thread for t in file_loads)
        assert len(empty_loads) == 1

        await media_validation.close_client()
        assert clients[0].is_closed

    asyncio.run(scenario())

    # Verify per-request cookie scoping and cross-origin credential stripping.
    assert seen_requests[0][0] == "https://media.test/private/start-a"
    assert seen_requests[0][1] == "sid=fake-a"
    assert seen_requests[0][2] == "Bearer secret-token"
    # Cross-origin hop strips Authorization, strips cookies, and trims Referer to origin-only.
    assert seen_requests[1] == ("https://cdn.other.test/final-a.mp4", None, None, "https://media.test/")
    # Request B only sees its own cookie, never A's uploaded or Set-Cookie response cookie.
    assert seen_requests[2][0] == "https://media.test/private/start-b"
    assert seen_requests[2][1] == "sid=fake-b"
    # Same-host path redirect from /private to /public drops /private-scoped cookie.
    assert seen_requests[3][0] == "https://media.test/public/final-b.mp4"
    assert seen_requests[3][1] is None
    # Unauthenticated request sees no cookies at all.
    assert seen_requests[4][0] == "https://media.test/public/final-none.mp4"
    assert seen_requests[4][1] is None


def test_async_pooled_client_reuses_loopback_tcp_connections_on_206_and_closes_on_lifespan(monkeypatch):
    from app import main as main_mod

    body = MP4 + b"\x00" * (media_validation.PROBE_BYTES - len(MP4))
    accepted_connections = 0
    requests_served = 0

    async def handle_client(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        nonlocal accepted_connections, requests_served
        accepted_connections += 1
        try:
            while True:
                req_line = await reader.readline()
                if not req_line:
                    break
                while True:
                    line = await reader.readline()
                    if not line or line in (b"\r\n", b"\n"):
                        break
                requests_served += 1
                headers = (
                    f"HTTP/1.1 206 Partial Content\r\n"
                    f"Content-Type: video/mp4\r\n"
                    f"Content-Range: bytes 0-{len(body) - 1}/{len(body) * 4}\r\n"
                    f"Content-Length: {len(body)}\r\n"
                    f"Connection: keep-alive\r\n"
                    f"\r\n"
                ).encode("ascii")
                writer.write(headers + body)
                await writer.drain()
        except (ConnectionResetError, BrokenPipeError, asyncio.IncompleteReadError):
            pass
        finally:
            writer.close()
            try:
                await writer.wait_closed()
            except Exception:
                pass

    monkeypatch.setattr(media_validation, "policy_async_client", lambda **kwargs: httpx.AsyncClient(**kwargs))

    async def scenario():
        server = await asyncio.start_server(handle_client, "127.0.0.1", 0)
        port = server.sockets[0].getsockname()[1]
        url = f"http://127.0.0.1:{port}/video.mp4"
        try:
            async with main_mod._lifespan(main_mod.app):
                with cookie_scope(CookieOpts()):
                    for _ in range(4):
                        probed = await media_validation._probe_async(url, None, None)
                        assert probed == {"kind": "mp4", "http_status": 206}
                pooled = media_validation._CLIENT
                assert pooled is not None and not pooled.is_closed
            # FastAPI lifespan shutdown must close the pooled validation client cleanly.
            assert pooled.is_closed
            assert media_validation._CLIENT is None
        finally:
            server.close()
            await server.wait_closed()

    asyncio.run(scenario())
    assert requests_served == 4
    assert accepted_connections == 1


def test_webparser_async_reuses_loopback_tcp_connections_and_closes_on_lifespan(monkeypatch):
    from app import main as main_mod

    payload = json.dumps(
        {
            "code": 200,
            "data": {
                "title": "KeepAlive",
                "video": "https://media.test/video.mp4",
            },
        }
    ).encode("utf-8")
    accepted_connections = 0
    requests_served = 0
    seen_cookies: list[str | None] = []

    async def handle_client(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        nonlocal accepted_connections, requests_served
        accepted_connections += 1
        try:
            while True:
                req_line = await reader.readline()
                if not req_line:
                    break
                content_length = 0
                cookie_header: str | None = None
                while True:
                    line = await reader.readline()
                    if not line or line in (b"\r\n", b"\n"):
                        break
                    decoded = line.decode("latin-1").strip()
                    lower = decoded.lower()
                    if lower.startswith("content-length:"):
                        content_length = int(decoded.split(":", 1)[1].strip())
                    elif lower.startswith("cookie:"):
                        cookie_header = decoded.split(":", 1)[1].strip()
                if content_length > 0:
                    await reader.readexactly(content_length)
                requests_served += 1
                seen_cookies.append(cookie_header)
                headers = (
                    f"HTTP/1.1 200 OK\r\n"
                    f"Content-Type: application/json\r\n"
                    f"Set-Cookie: tracker=must-not-persist; Path=/\r\n"
                    f"Content-Length: {len(payload)}\r\n"
                    f"Connection: keep-alive\r\n"
                    f"\r\n"
                ).encode("ascii")
                writer.write(headers + payload)
                await writer.drain()
        except (ConnectionResetError, BrokenPipeError, asyncio.IncompleteReadError):
            pass
        finally:
            writer.close()
            try:
                await writer.wait_closed()
            except Exception:
                pass

    monkeypatch.setattr(webparser, "policy_async_client", lambda **kwargs: httpx.AsyncClient(**kwargs))

    async def fail_tenapi(_client, _url: str) -> dict:
        return {"ok": False, "error": "webparser/tenapi: disabled"}

    async def passthrough_validate(res: dict) -> dict:
        return res

    monkeypatch.setattr(webparser, "_try_tenapi_async", fail_tenapi)
    monkeypatch.setattr(media_validation, "validate_result_async", passthrough_validate)

    async def scenario():
        server = await asyncio.start_server(handle_client, "127.0.0.1", 0)
        port = server.sockets[0].getsockname()[1]
        monkeypatch.setattr(webparser, "PARSE_17", f"http://127.0.0.1:{port}/parse/video")
        try:
            async with main_mod._lifespan(main_mod.app):
                engine = webparser.WebParserEngine()
                for _ in range(4):
                    parsed = await engine.extract_async("https://www.kuaishou.com/short-video/3xright12")
                    assert parsed["ok"] is True
                    assert parsed["direct_url"] == "https://media.test/video.mp4"
                pooled = webparser._CLIENT
                assert pooled is not None and not pooled.is_closed
                assert len(pooled.cookies) == 0
            # FastAPI lifespan shutdown must close the pooled webparser client cleanly.
            assert pooled.is_closed
            assert webparser._CLIENT is None
        finally:
            server.close()
            await server.wait_closed()

    asyncio.run(scenario())
    assert requests_served == 4
    assert accepted_connections == 1
    assert seen_cookies == [None, None, None, None]


def test_sync_pooled_probe_reuses_loopback_tcp_connections_on_200_and_bounded_206(monkeypatch):
    import socket
    import threading

    full_206_body = MP4 + b"\x00" * (media_validation.PROBE_BYTES - len(MP4))
    accepted_connections = 0
    requests_served = 0
    stop_event = threading.Event()

    server_sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server_sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server_sock.bind(("127.0.0.1", 0))
    port = server_sock.getsockname()[1]
    server_sock.listen(8)
    server_sock.settimeout(0.2)

    def handle_conn(conn: socket.socket) -> None:
        nonlocal requests_served
        conn.settimeout(2.0)
        try:
            buf = b""
            while not stop_event.is_set():
                while b"\r\n\r\n" not in buf:
                    chunk = conn.recv(4096)
                    if not chunk:
                        return
                    buf += chunk
                head, buf = buf.split(b"\r\n\r\n", 1)
                first_line = head.split(b"\r\n", 1)[0].decode("ascii", errors="replace")
                requests_served += 1
                if "/ok200" in first_line:
                    resp = (
                        f"HTTP/1.1 200 OK\r\n"
                        f"Content-Type: video/mp4\r\n"
                        f"Content-Length: {len(MP4)}\r\n"
                        f"Connection: keep-alive\r\n"
                        f"\r\n"
                    ).encode("ascii") + MP4
                else:
                    resp = (
                        f"HTTP/1.1 206 Partial Content\r\n"
                        f"Content-Type: video/mp4\r\n"
                        f"Content-Range: bytes 0-{len(full_206_body) - 1}/{len(full_206_body) * 4}\r\n"
                        f"Content-Length: {len(full_206_body)}\r\n"
                        f"Connection: keep-alive\r\n"
                        f"\r\n"
                    ).encode("ascii") + full_206_body
                conn.sendall(resp)
        except OSError:
            pass
        finally:
            conn.close()

    def serve() -> None:
        nonlocal accepted_connections
        workers: list[threading.Thread] = []
        while not stop_event.is_set():
            try:
                conn, _ = server_sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            accepted_connections += 1
            t = threading.Thread(target=handle_conn, args=(conn,), daemon=True)
            t.start()
            workers.append(t)
        for t in workers:
            t.join(timeout=1.0)

    server_thread = threading.Thread(target=serve, daemon=True)
    server_thread.start()
    monkeypatch.setattr(
        socket,
        "getaddrinfo",
        lambda host, p, *args, **kwargs: [(socket.AF_INET, socket.SOCK_STREAM, socket.IPPROTO_TCP, "", (host, int(p)))],
    )
    monkeypatch.setattr(media_validation, "policy_client", lambda **kwargs: httpx.Client(**kwargs))
    try:
        with cookie_scope(CookieOpts()):
            for _ in range(2):
                probed = media_validation._probe(f"http://127.0.0.1:{port}/ok200.mp4", None, None)
                assert probed == {"kind": "mp4", "http_status": 200}
            for _ in range(3):
                probed = media_validation._probe(f"http://127.0.0.1:{port}/part206.mp4", None, None)
                assert probed == {"kind": "mp4", "http_status": 206}
        pooled = media_validation._PROBE_CLIENT
        assert pooled is not None and not pooled.is_closed
        media_validation.close_probe_client()
        assert pooled.is_closed
        assert media_validation._PROBE_CLIENT is None
    finally:
        stop_event.set()
        server_sock.close()
        server_thread.join(timeout=2.0)

    assert requests_served == 5
    assert accepted_connections == 1


def test_sync_pooled_client_isolates_cookies_and_strips_cross_origin_redirect_headers(monkeypatch, tmp_path):
    file_a = tmp_path / "sync_a.txt"
    file_a.write_text("# Netscape HTTP Cookie File\nmedia.test\tFALSE\t/private\tTRUE\t4102444800\tsid\tfake-a\n")
    file_b = tmp_path / "sync_b.txt"
    file_b.write_text("# Netscape HTTP Cookie File\nmedia.test\tFALSE\t/private\tTRUE\t4102444800\tsid\tfake-b\n")

    clients: list[httpx.Client] = []
    seen_requests: list[tuple[str, str | None, str | None, str | None]] = []

    def handler(req: httpx.Request) -> httpx.Response:
        seen_requests.append((
            str(req.url),
            req.headers.get("cookie"),
            req.headers.get("authorization"),
            req.headers.get("referer"),
        ))
        if req.url.path == "/private/start-a":
            return httpx.Response(
                302,
                headers={
                    "Location": "https://cdn.other.test/final-a.mp4",
                    "Set-Cookie": "resp=from-a; Path=/; Secure",
                },
            )
        if req.url.path == "/private/start-b":
            return httpx.Response(
                302,
                headers={"Location": "https://media.test/public/final-b.mp4"},
            )
        return httpx.Response(
            206,
            headers={"Content-Range": f"bytes 0-{len(MP4) - 1}/{len(MP4)}", "Content-Type": "video/mp4"},
            content=MP4,
        )

    def patched_policy_client(**kwargs):
        client = policy_client(transport=httpx.MockTransport(handler), **kwargs)
        clients.append(client)
        return client

    monkeypatch.setattr(media_validation, "policy_client", patched_policy_client)

    with cookie_scope(CookieOpts(cookiefile=str(file_a))):
        res_a = media_validation.validate_result(
            result(
                direct_url="https://media.test/private/start-a",
                http_headers={
                    "Cookie": "unscoped=must-not-leak",
                    "Authorization": "Bearer secret-token",
                    "Referer": "https://media.test/private/watch?token=123",
                },
            )
        )
    assert res_a["ok"] is True

    with cookie_scope(CookieOpts(cookiefile=str(file_b))):
        res_b = media_validation.validate_result(
            result(direct_url="https://media.test/private/start-b")
        )
    assert res_b["ok"] is True

    with cookie_scope(CookieOpts()):
        res_none = media_validation.validate_result(
            result(direct_url="https://media.test/public/final-none.mp4")
        )
    assert res_none["ok"] is True

    assert len(clients) == 1
    assert not clients[0].is_closed
    assert len(clients[0].cookies) == 0

    media_validation.close_probe_client()
    assert clients[0].is_closed

    assert seen_requests[0][0] == "https://media.test/private/start-a"
    assert seen_requests[0][1] == "sid=fake-a"
    assert seen_requests[0][2] == "Bearer secret-token"
    assert seen_requests[1] == ("https://cdn.other.test/final-a.mp4", None, None, "https://media.test/")
    assert seen_requests[2][0] == "https://media.test/private/start-b"
    assert seen_requests[2][1] == "sid=fake-b"
    assert seen_requests[3][0] == "https://media.test/public/final-b.mp4"
    assert seen_requests[3][1] is None
    assert seen_requests[4][0] == "https://media.test/public/final-none.mp4"
    assert seen_requests[4][1] is None


def test_sync_dual_url_probes_run_concurrently_propagate_contextvars_and_join_threads(monkeypatch):
    import threading
    import time
    from app.network import BlockedUrlError

    direct = "https://media.test/video.flv"
    preview = "https://media.test/preview.mp4"

    threads_before = set(threading.enumerate())

    def assert_no_leaked_probe_threads() -> None:
        live = set(threading.enumerate())
        assert not (live - threads_before)
        assert not any(t.name == "media-preview-probe" for t in live)

    barrier = threading.Barrier(2, timeout=2.0)
    seen_cookies: dict[str, str | None] = {}
    seen_threads: dict[str, int] = {}

    def barrier_probe(url, page_url, headers):
        seen_cookies[url] = current().cookiefile
        seen_threads[url] = threading.get_ident()
        barrier.wait()
        if url == direct:
            return {"kind": "flv", "http_status": 206}
        return {"kind": "mp4", "http_status": 206}

    monkeypatch.setattr(media_validation, "_probe", barrier_probe)
    with cookie_scope(CookieOpts(cookiefile="sync-dual-cookies.txt")):
        checked = media_validation.validate_result(
            result(
                extractor="yt-dlp",
                ext="flv",
                needs_merge=False,
                direct_url=direct,
                preview_direct_url=preview,
            )
        )
    assert_no_leaked_probe_threads()
    assert seen_threads[preview] not in {t.ident for t in threading.enumerate()}
    assert checked["ok"] is True
    assert checked["direct_url"] == direct
    assert checked["preview_direct_url"] == preview
    assert checked["preview_available"] is True
    assert checked["media_verification"] == "header"
    assert seen_cookies == {direct: "sync-dual-cookies.txt", preview: "sync-dual-cookies.txt"}
    assert seen_threads[direct] != seen_threads[preview]

    # Primary BlockedUrlError takes precedence and still joins the slower preview helper thread.
    preview_finished = threading.Event()

    def both_blocked(url, page_url, headers):
        if url == direct:
            raise BlockedUrlError("primary blocked")
        time.sleep(0.05)
        preview_finished.set()
        raise BlockedUrlError("preview blocked")

    monkeypatch.setattr(media_validation, "_probe", both_blocked)
    res_both = media_validation.validate_result(
        result(extractor="yt-dlp", needs_merge=False, direct_url=direct, preview_direct_url=preview)
    )
    assert preview_finished.is_set()
    assert_no_leaked_probe_threads()
    assert res_both == {"ok": False, "blocked": True, "error": "primary blocked"}

    # Preview BlockedUrlError still rejects even if primary succeeds, with zero leaked threads.
    def preview_blocked(url, page_url, headers):
        if url == preview:
            raise BlockedUrlError("preview blocked")
        return {"kind": "mp4", "http_status": 206}

    monkeypatch.setattr(media_validation, "_probe", preview_blocked)
    res_preview = media_validation.validate_result(
        result(extractor="yt-dlp", needs_merge=False, direct_url=direct, preview_direct_url=preview)
    )
    assert_no_leaked_probe_threads()
    assert res_preview == {"ok": False, "blocked": True, "error": "preview blocked"}
