"""Synthetic Cookie-scope checks for share-page HTTPX and curl fallback requests."""

from __future__ import annotations

from contextlib import nullcontext
import sys
from types import SimpleNamespace

import httpx
import pytest

from app.cookies import CookieOpts, cookie_scope
from app.engines import sharepage
from app.network import BlockedUrlError, policy_client


pytestmark = pytest.mark.usefixtures("mock_public_dns")


CHAIN = [
    "https://share.test/private/page",
    "https://share.test/public/page",
    "https://child.share.test/public/page",
    "http://share.test/public/page",
    "https://other.test/private/page",
]
EXPECTED_COOKIES = [
    {"private": "fake-private", "domain": "fake-domain", "secure": "fake-secure", "plain": "fake-plain"},
    {"domain": "fake-domain", "secure": "fake-secure", "plain": "fake-plain"},
    {"domain": "fake-domain"},
    {"domain": "fake-domain", "plain": "fake-plain"},
    {"other": "fake-other"},
]


@pytest.fixture
def synthetic_cookies(tmp_path):
    path = tmp_path / "synthetic-cookies.txt"
    path.write_text(
        "# Netscape HTTP Cookie File\n"
        "share.test\tFALSE\t/private\tTRUE\t4102444800\tprivate\tfake-private\n"
        ".share.test\tTRUE\t/\tFALSE\t4102444800\tdomain\tfake-domain\n"
        "share.test\tFALSE\t/\tTRUE\t4102444800\tsecure\tfake-secure\n"
        "share.test\tFALSE\t/\tFALSE\t4102444800\tplain\tfake-plain\n"
        "share.test\tFALSE\t/private-other\tFALSE\t4102444800\twrongpath\tfake-wrongpath\n"
        "share.test\tFALSE\t/\tFALSE\t1\texpired\tfake-expired\n"
        "other.test\tFALSE\t/\tTRUE\t4102444800\tother\tfake-other\n"
        "unrelated.test\tFALSE\t/\tTRUE\t4102444800\tunrelated\tfake-unrelated\n",
        encoding="utf-8",
    )
    return CookieOpts(cookiefile=str(path))


def _cookie_values(headers):
    header = httpx.Headers(headers).get("Cookie", "")
    return dict(part.strip().split("=", 1) for part in header.split(";") if part.strip())


def _install_httpx(monkeypatch, handler):
    monkeypatch.setattr(
        sharepage, "policy_client",
        lambda **kwargs: policy_client(transport=httpx.MockTransport(handler), **kwargs),
    )


def _install_curl(monkeypatch, get):
    # No import of a real curl transport and no external request is needed.
    class FakeSession:
        def __init__(self, *, trust_env, curl_options, **kwargs):
            assert trust_env is False
            assert curl_options

        def __enter__(self):
            return self

        def __exit__(self, *args):
            pass

        def get(self, *args, **kwargs):
            return get(*args, **kwargs)

    monkeypatch.setitem(sys.modules, "curl_cffi", SimpleNamespace(requests=SimpleNamespace(Session=FakeSession)))
    monkeypatch.setitem(sys.modules, "curl_cffi.const", SimpleNamespace(CurlOpt=SimpleNamespace(RESOLVE=10203)))


@pytest.mark.parametrize("reuse_client", [False, True])
def test_httpx_recalculates_cookie_scope_on_every_hop(monkeypatch, synthetic_cookies, reuse_client):
    seen = []

    def respond(request):
        index = CHAIN.index(str(request.url))
        seen.append((str(request.url), _cookie_values(request.headers)))
        if index + 1 < len(CHAIN):
            return httpx.Response(302, headers={"Location": CHAIN[index + 1]})
        return httpx.Response(200, text="synthetic share page")

    _install_httpx(monkeypatch, respond)
    with cookie_scope(synthetic_cookies):
        session = sharepage._share_client(follow_redirects=True, headers={"Cookie": "default=forbidden"}) if reuse_client else nullcontext(None)
        with session as client:
            response = sharepage._fetch(
                CHAIN[0], {"Cookie": "override=forbidden", "cOOkIe": "duplicate=forbidden"}, client=client,
            )
    assert response.status_code == 200
    assert seen == list(zip(CHAIN, EXPECTED_COOKIES))


def test_curl_fallback_uses_scoped_headers_instead_of_flat_cookie_dict(monkeypatch, synthetic_cookies):
    seen = []

    def fail_httpx(request):
        raise httpx.ConnectError("synthetic transport failure", request=request)

    def curl_get(url, **kwargs):
        assert "cookies" not in kwargs
        assert kwargs["allow_redirects"] is False
        index = CHAIN.index(url)
        seen.append((url, _cookie_values(kwargs["headers"])))
        if index + 1 < len(CHAIN):
            return SimpleNamespace(status_code=302, headers={"location": CHAIN[index + 1]}, url=url, text="")
        return SimpleNamespace(status_code=200, headers={}, url=url, text="synthetic share page")

    _install_httpx(monkeypatch, fail_httpx)
    _install_curl(monkeypatch, curl_get)
    with cookie_scope(synthetic_cookies):
        response = sharepage._fetch(CHAIN[0], {"Cookie": "override=forbidden", "cOOkIe": "duplicate=forbidden"})
    assert response.status_code == 200
    assert seen == list(zip(CHAIN, EXPECTED_COOKIES))


@pytest.mark.parametrize("use_curl", [False, True])
def test_no_cookie_header_can_bypass_an_empty_jar(monkeypatch, use_curl):
    seen = []

    def respond(request):
        if use_curl:
            raise httpx.ConnectError("synthetic transport failure", request=request)
        seen.append(_cookie_values(request.headers))
        return httpx.Response(200, text="synthetic share page")

    def curl_get(url, **kwargs):
        assert "cookies" not in kwargs
        seen.append(_cookie_values(kwargs["headers"]))
        return SimpleNamespace(status_code=200, headers={}, url=url, text="synthetic share page")

    _install_httpx(monkeypatch, respond)
    _install_curl(monkeypatch, curl_get)
    with cookie_scope(CookieOpts()):
        sharepage._fetch(CHAIN[0], {"Cookie": "override=forbidden"})
    assert seen == [{}]


def test_both_transports_stop_before_a_blocked_redirect(monkeypatch, synthetic_cookies):
    httpx_seen, curl_seen = [], []
    blocked = "https://www.netflix.com/title/80057281"

    def respond(request):
        httpx_seen.append(str(request.url))
        return httpx.Response(302, headers={"Location": blocked})

    def curl_get(url, **kwargs):
        curl_seen.append(url)
        assert _cookie_values(kwargs["headers"]) == EXPECTED_COOKIES[0]
        return SimpleNamespace(status_code=302, headers={"location": blocked}, url=url, text="")

    _install_httpx(monkeypatch, respond)
    _install_curl(monkeypatch, curl_get)
    with cookie_scope(synthetic_cookies), pytest.raises(BlockedUrlError, match="Netflix"):
        sharepage._fetch(CHAIN[0], {})
    assert httpx_seen == [CHAIN[0]]
    assert curl_seen == []

    def unavailable(request):
        raise httpx.ConnectError("synthetic unavailable", request=request)

    _install_httpx(monkeypatch, unavailable)
    with cookie_scope(synthetic_cookies), pytest.raises(BlockedUrlError, match="Netflix"):
        sharepage._fetch(CHAIN[0], {})
    assert curl_seen == [CHAIN[0]]


_DOUYIN_ID = "7715717300212616458"
_DOUYIN_STUB_HTML = (
    '<html><script>window._ROUTER_DATA = {"loaderData":{"video_(id)/page":'
    '{"itemId":"7715717300212616458","serverToken":""}}};</script></html>'
)
_DOUYIN_FULL_HTML = (
    '<html><script>window._ROUTER_DATA = {"loaderData":{"video_(id)/page":{"videoInfoRes":{"item_list":[{'
    '"aweme_id":"7715717300212616458","desc":"谁杀了人？",'
    '"video":{"play_addr":{"uri":"v0d00fg10000dc9rnl7og65r5abav8tg",'
    '"url_list":["https://aweme.snssdk.com/aweme/v1/playwm/?video_id=v0d00fg10000dc9rnl7og65r5abav8tg&ratio=720p&line=0"]}}'
    '}]}}}}; </script></html>'
)


def test_douyin_registers_guest_ttwid_without_sending_user_cookies(monkeypatch, synthetic_cookies):
    calls = []

    def respond(request):
        url = str(request.url)
        cookies = _cookie_values(request.headers)
        calls.append((request.method, url, cookies))
        if url == sharepage.TTWID_REGISTER_URL:
            assert cookies == {}
            return httpx.Response(
                200,
                json={"status_code": 0},
                headers={"Set-Cookie": "ttwid=guest-ttwid-123; Path=/; Secure; HttpOnly"},
            )
        if url == f"https://www.iesdouyin.com/share/video/{_DOUYIN_ID}/":
            assert cookies == {"ttwid": "guest-ttwid-123"}
            return httpx.Response(200, text=_DOUYIN_FULL_HTML)
        raise AssertionError(f"unexpected request: {url}")

    _install_httpx(monkeypatch, respond)
    with cookie_scope(synthetic_cookies):
        res = sharepage._extract_douyin(f"https://www.douyin.com/video/{_DOUYIN_ID}")
    assert res["ok"] is True
    assert res["title"] == "谁杀了人？"
    assert res["direct_url"] == "https://aweme.snssdk.com/aweme/v1/play/?video_id=v0d00fg10000dc9rnl7og65r5abav8tg&ratio=720p&line=0"
    assert [url for _, url, _ in calls] == [
        sharepage.TTWID_REGISTER_URL,
        f"https://www.iesdouyin.com/share/video/{_DOUYIN_ID}/",
    ]


def test_douyin_retries_with_share_page_set_cookie_when_register_fails(monkeypatch):
    share_hits = []

    def respond(request):
        url = str(request.url)
        cookies = _cookie_values(request.headers)
        if url == sharepage.TTWID_REGISTER_URL:
            return httpx.Response(503, text="unavailable")
        if url == f"https://www.iesdouyin.com/share/video/{_DOUYIN_ID}/":
            share_hits.append(cookies)
            if cookies.get("ttwid") == "share-ttwid-456":
                return httpx.Response(200, text=_DOUYIN_FULL_HTML)
            return httpx.Response(
                200,
                text=_DOUYIN_STUB_HTML,
                headers={"Set-Cookie": "ttwid=share-ttwid-456; Domain=.iesdouyin.com; Path=/; HttpOnly"},
            )
        raise AssertionError(f"unexpected request: {url}")

    _install_httpx(monkeypatch, respond)
    with cookie_scope(CookieOpts()):
        res = sharepage._extract_douyin(f"https://www.douyin.com/video/{_DOUYIN_ID}")
    assert res["ok"] is True
    assert share_hits == [{}, {"ttwid": "share-ttwid-456"}]


def test_douyin_dewatermark_and_browser_static_asset_filter():
    from app.engines import douyin_browser

    assert (
        sharepage._dewatermark("https://m.douyin.com/aweme/v1/playwm/?video_id=v0d00&ratio=720p&line=0")
        == "https://aweme.snssdk.com/aweme/v1/play/?video_id=v0d00&ratio=720p&line=0"
    )
    assert (
        sharepage._dewatermark("https://aweme.snssdk.com/aweme/v1/playwm/?video_id=v0d00&ratio=720p&line=0")
        == "https://aweme.snssdk.com/aweme/v1/play/?video_id=v0d00&ratio=720p&line=0"
    )
    assert not douyin_browser._looks_video(
        "https://lf-douyin-mobile.bytecdn.com/obj/growth-douyin-share/growth/douyin_ug/static/js/video.76ad7346.js"
    )
    assert douyin_browser._looks_video(
        "https://v5-dy-ov-experiment.zjcdn.com/abc/video/tos/cn/xyz?mime_type=video_mp4"
    )

