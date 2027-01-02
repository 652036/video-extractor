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
    assert seen == [
        ("https://media.test/video.flv", "direct"),
        ("https://media.test/muxed.mp4", "preview"),
    ]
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


def test_validation_skips_preflight_dns_for_probed_fields_and_sets_url_policy_checked(monkeypatch):
    import socket
    from app import extract, network

    dns_hosts: list[str] = []

    def counting_getaddrinfo(host, port, type=0):
        dns_hosts.append(host)
        ip = "10.0.0.5" if host == "private.example" else "93.184.216.34"
        return [(socket.AF_INET, socket.SOCK_STREAM, socket.IPPROTO_TCP, "", (ip, port))]

    monkeypatch.setattr(network.socket, "getaddrinfo", counting_getaddrinfo)

    def mp4_handler(_request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            206,
            headers={"Content-Range": f"bytes 0-{len(MP4) - 1}/{len(MP4)}", "Content-Type": "video/mp4"},
            content=MP4,
        )

    install_transport(monkeypatch, mp4_handler)
    real_policy_async_client = media_validation.policy_async_client
    monkeypatch.setattr(
        media_validation,
        "policy_async_client",
        lambda **kwargs: real_policy_async_client(transport=httpx.MockTransport(mp4_handler), **kwargs),
    )

    candidate = {
        "ok": True,
        "extractor": "share-page",
        "page_url": "https://page.example/video/1",
        "direct_url": "https://cdn.example/video.mp4",
        "preview_direct_url": "https://preview.example/preview.mp4",
        "thumbnail": "https://thumb.example/poster.jpg",
    }

    # 1. Sync validate_result: pre-flight resolves page_url + thumbnail; probes resolve direct_url + preview_direct_url once each.
    dns_hosts.clear()
    with cookie_scope(CookieOpts()):
        sync_checked = media_validation.validate_result(candidate)
    assert sync_checked["ok"] is True
    assert sync_checked["_url_policy_checked"] is True
    assert sync_checked["_media_checked"] is True
    assert dns_hosts == ["page.example", "thumb.example", "cdn.example", "preview.example"]

    # 2. Async validate_result_async: same 4 total lookups (no pre-flight duplicate for probed media fields).
    async def run_async_checks():
        await media_validation.close_client()
        dns_hosts.clear()
        with cookie_scope(CookieOpts()):
            async_checked = await media_validation.validate_result_async(candidate)
        assert async_checked["ok"] is True
        assert async_checked["_url_policy_checked"] is True
        assert async_checked["_media_checked"] is True
        assert set(dns_hosts) == {"page.example", "thumb.example", "cdn.example", "preview.example"}
        assert len(dns_hosts) == 4

        # 3. _race skips async_blocked_result_url when _url_policy_checked is True.
        race_calls: list[dict] = []
        orig_async_blocked = extract.async_blocked_result_url

        async def spy_async_blocked(res):
            race_calls.append(res)
            return await orig_async_blocked(res)

        monkeypatch.setattr(extract, "async_blocked_result_url", spy_async_blocked)

        class CheckedAsyncEngine:
            name = "checked-async"

            async def extract_async(self, _url: str) -> dict:
                return dict(async_checked)

        winner, errors, _ = await extract._race(
            [CheckedAsyncEngine()],
            "https://page.example/video/1",
            deadline=asyncio.get_running_loop().time() + 10.0,
            per_timeout=5.0,
        )
        assert winner is not None and winner["ok"] is True
        assert winner["_url_policy_checked"] is True
        assert errors == []
        assert race_calls == []

        # 4. _race still runs async_blocked_result_url when _url_policy_checked is absent.
        async def unflagged_run_engine(_engine, _url, _timeout):
            return {
                "ok": True,
                "extractor": "raw",
                "page_url": "https://page.example/video/1",
                "direct_url": "https://private.example/secret.mp4",
            }

        monkeypatch.setattr(extract, "_run_engine", unflagged_run_engine)
        winner_blocked, _, _ = await extract._race(
            [CheckedAsyncEngine()],
            "https://page.example/video/1",
            deadline=asyncio.get_running_loop().time() + 10.0,
            per_timeout=5.0,
        )
        assert winner_blocked is not None
        assert winner_blocked["ok"] is False
        assert winner_blocked.get("blocked") is True
        assert len(race_calls) == 1
        await media_validation.close_client()

    asyncio.run(run_async_checks())

    # 5. Unprobed merge_metadata URLs (direct_url when preview_direct_url is absent) are always resolved in pre-flight.
    dns_hosts.clear()
    with cookie_scope(CookieOpts()):
        merge_ok = media_validation.validate_result(
            {
                "ok": True,
                "extractor": "yt-dlp",
                "needs_merge": True,
                "page_url": "https://page.example/video/2",
                "direct_url": "https://unprobed.example/video_only.mp4",
                "preview_direct_url": None,
                "thumbnail": "https://thumb.example/poster.jpg",
            }
        )
    assert merge_ok["ok"] is True
    assert merge_ok["media_verification"] == "requires_merge"
    assert merge_ok["_url_policy_checked"] is True
    assert dns_hosts == ["page.example", "unprobed.example", "thumb.example"]

    dns_hosts.clear()
    with cookie_scope(CookieOpts()):
        merge_blocked = media_validation.validate_result(
            {
                "ok": True,
                "extractor": "yt-dlp",
                "needs_merge": True,
                "page_url": "https://page.example/video/3",
                "direct_url": "https://private.example/video_only.mp4",
                "preview_direct_url": None,
            }
        )
    assert merge_blocked["ok"] is False
    assert merge_blocked.get("blocked") is True

    # 6. Passing fallback branches (merge_metadata with 403 preview, browser_cookie_download fallback) set _url_policy_checked=True.
    install_transport(monkeypatch, lambda _req: httpx.Response(403, content=b"Forbidden"))
    with cookie_scope(CookieOpts()):
        merge_fallback = media_validation.validate_result(
            {
                "ok": True,
                "extractor": "yt-dlp",
                "needs_merge": True,
                "page_url": "https://page.example/video/4",
                "direct_url": "https://unprobed.example/v.mp4",
                "preview_direct_url": "https://preview.example/p.mp4",
            }
        )
    assert merge_fallback["ok"] is True
    assert merge_fallback["media_verification"] == "preview_unavailable"
    assert merge_fallback["preview_direct_url"] is None
    assert merge_fallback["_url_policy_checked"] is True

    with cookie_scope(CookieOpts(cookies_from_browser="chrome")):
        browser_fallback = media_validation.validate_result(
            {
                "ok": True,
                "extractor": "yt-dlp",
                "needs_merge": False,
                "page_url": "https://page.example/video/5",
                "direct_url": "https://cdn.example/v.mp4",
            }
        )
    assert browser_fallback["ok"] is True
    assert browser_fallback["direct_url"] is None
    assert browser_fallback["_url_policy_checked"] is True
