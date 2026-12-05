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
    monkeypatch.setitem(sys.modules, "curl_cffi", SimpleNamespace(requests=SimpleNamespace(get=get)))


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
    assert curl_seen == [CHAIN[0]]
