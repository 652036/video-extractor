"""Regression fixtures use synthetic media and in-memory transports only."""

import json

import httpx
import pytest

from app import download, media_validation
from app.cookies import CookieOpts, cookie_scope, current
from app.engines import douyin_browser, sharepage, webparser, ytdlp
from app.media_content import media_kind
from app.network import policy_client
from app.util import looks_like_login_error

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
