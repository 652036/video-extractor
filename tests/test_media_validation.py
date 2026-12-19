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
