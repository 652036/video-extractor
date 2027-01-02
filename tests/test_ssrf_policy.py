"""Controlled local/fixture unit tests for outbound URL policy and SSRF protections."""

from __future__ import annotations

import asyncio
import gzip
import json
import logging
import socket
import sys
import time
from types import SimpleNamespace

from fastapi.testclient import TestClient
import httpcore
import httpx
import pytest

from app import extract, main as app_main, media_validation, network, preview
from app.cookies import CookieOpts, cookie_scope
from app.engines import douyin_browser, sharepage
from app.jobs import JobStore
from app.main import app as fastapi_app
from app.network import (
    BlockedUrlError,
    _PinnedAsyncBackend,
    _PinnedSyncBackend,
    async_blocked_result_url,
    blocked_result_url,
    configure_playwright_context,
    enforce_playwright_route,
    enforce_playwright_websocket,
    ensure_allowed_url,
    policy_async_client,
    policy_client,
)
from app.resources import CapacityLimiter, SlidingWindowRateLimiter


MP4 = b"\x00\x00\x00\x18ftypisom" + b"\x00" * 16


def _fake_addrinfo(ips: list[str], port: int = 80):
    rows = []
    for ip in ips:
        family = socket.AF_INET6 if ":" in ip else socket.AF_INET
        sockaddr = (ip, port, 0, 0) if family == socket.AF_INET6 else (ip, port)
        rows.append((family, socket.SOCK_STREAM, socket.IPPROTO_TCP, "", sockaddr))
    return rows


@pytest.fixture
def canary_server():
    return SimpleNamespace(port=18080, hits=[], url="http://127.0.0.1:18080/canary-marker")


@pytest.mark.parametrize(
    "url",
    [
        "http://127.0.0.1/canary",
        "http://127.0.0.1:8080/canary",
        "http://127.1/canary",
        "http://2130706433/canary",
        "http://0x7f000001/canary",
        "http://[::1]/canary",
        "http://[::1]:8080/canary",
        "http://localhost/canary",
        "http://sub.localhost/canary",
        "http://169.254.169.254/latest/meta-data/",
        "http://[fe80::1]/canary",
        "http://10.0.0.1/internal",
        "http://172.16.0.1/internal",
        "http://192.168.1.1/internal",
        "http://[fc00::1]/internal",
        "http://100.64.0.1/cgnat",
        "http://0.0.0.0/unspec",
        "http://[::]/unspec",
        "http://224.0.0.1/multicast",
        "http://[ff02::1]/multicast",
        "http://240.0.0.1/reserved",
        "http://[::ffff:127.0.0.1]/mapped-loopback",
        "http://[::ffff:10.0.0.1]/mapped-private",
        "http://[::ffff:169.254.169.254]/mapped-link-local",
        "file:///canary",
        "ftp://93.184.216.34/video.mp4",
        "gopher://127.0.0.1:6379/_INFO",
        "javascript:alert(1)",
        "data:text/plain,hello",
        "http://user:pass@93.184.216.34/video.mp4",
        "https://user@93.184.216.34/video.mp4",
        "https://:@93.184.216.34/video.mp4",
        "",
        "   ",
    ],
)
def test_ensure_allowed_url_rejects_non_public_and_non_http_urls(url, monkeypatch):
    def resolve_loopback_alias(host, port, *, type):
        assert host in {"127.1", "2130706433", "0x7f000001"}
        return _fake_addrinfo(["127.0.0.1"], port)

    monkeypatch.setattr(network.socket, "getaddrinfo", resolve_loopback_alias)
    with pytest.raises(BlockedUrlError):
        ensure_allowed_url(url)


def test_ensure_allowed_url_allows_public_ips_and_blocks_private_dns_answers(monkeypatch):
    ensure_allowed_url("https://93.184.216.34/video.mp4")
    ensure_allowed_url("https://[2606:4700:4700::1111]/video.mp4")

    monkeypatch.setattr(
        network.socket,
        "getaddrinfo",
        lambda host, port, type=0: _fake_addrinfo(["93.184.216.34", "10.0.0.5"], port),
    )
    with pytest.raises(BlockedUrlError):
        ensure_allowed_url("https://mixed.example/video.mp4")

    monkeypatch.setattr(
        network.socket,
        "getaddrinfo",
        lambda host, port, type=0: _fake_addrinfo(["93.184.216.34"], port),
    )
    ensure_allowed_url("https://public.example/video.mp4")


def test_blocked_result_url_rejects_non_http_and_private_fields():
    assert blocked_result_url({"direct_url": "file:///canary"}) is not None
    assert blocked_result_url({"direct_url": "http://127.0.0.1/video.mp4"}) is not None
    assert blocked_result_url({"thumbnail": "http://169.254.169.254/latest/meta-data/"}) is not None
    assert blocked_result_url({"preview_direct_url": "http://10.0.0.1/v.mp4"}) is not None
    assert blocked_result_url({"page_url": "http://user:pass@93.184.216.34/v"}) is not None
    assert blocked_result_url({"direct_url": "https://93.184.216.34/video.mp4"}) is None


def test_pinned_sync_backend_blocks_dns_rebinding_and_pins_validated_ip(monkeypatch):
    # Verify policy_client selects _check_request_static for _PolicyHTTPTransport
    # and falls back to _check_request for custom/mock transports.
    with policy_client() as pinned_client:
        assert pinned_client.event_hooks["request"][-1] is network._check_request_static
    with policy_client(transport=httpx.MockTransport(lambda _req: httpx.Response(200))) as mock_client:
        assert mock_client.event_hooks["request"][-1] is network._check_request

    calls = {"count": 0}

    def loopback_getaddrinfo(host, port, type=0):
        calls["count"] += 1
        return _fake_addrinfo(["127.0.0.1"], port)

    monkeypatch.setattr(network.socket, "getaddrinfo", loopback_getaddrinfo)
    with policy_client(follow_redirects=True) as client:
        for static_blocked in (
            "http://127.0.0.1/canary",
            "http://localhost/canary",
            "https://www.netflix.com/title/1",
        ):
            with pytest.raises(BlockedUrlError):
                client.get(static_blocked)
        assert calls["count"] == 0

        with pytest.raises(BlockedUrlError):
            client.get("http://rebind.example/video.mp4")
    # Pinned sync transport resolves DNS once at connect time instead of duplicating in the request hook.
    assert calls["count"] == 1

    # Verify connect_tcp connects directly to the validated IP and blocks DNS rebinding on subsequent connects.
    connected_hosts: list[str] = []
    rebind_calls = {"count": 0}

    def rebinding_getaddrinfo(host, port, type=0):
        rebind_calls["count"] += 1
        ip = "93.184.216.34" if rebind_calls["count"] == 1 else "127.0.0.1"
        return _fake_addrinfo([ip], port)

    monkeypatch.setattr(network.socket, "getaddrinfo", rebinding_getaddrinfo)

    def fake_super_connect(self, host, port, timeout=None, local_address=None, socket_options=None):
        connected_hosts.append(host)
        return SimpleNamespace()

    monkeypatch.setattr(httpcore.SyncBackend, "connect_tcp", fake_super_connect)
    backend = _PinnedSyncBackend()
    backend.connect_tcp("cdn.example", 443)
    assert connected_hosts == ["93.184.216.34"]
    assert rebind_calls["count"] == 1

    with pytest.raises(BlockedUrlError):
        backend.connect_tcp("cdn.example", 443)
    assert connected_hosts == ["93.184.216.34"]
    assert rebind_calls["count"] == 2

    with pytest.raises(BlockedUrlError):
        backend.connect_unix_socket("/tmp/test.sock")


def test_pinned_async_backend_blocks_dns_rebinding_and_pins_validated_ip(monkeypatch):
    async def scenario():
        calls = {"count": 0}

        def loopback_getaddrinfo(host, port, type=0):
            calls["count"] += 1
            return _fake_addrinfo(["127.0.0.1"], port)

        monkeypatch.setattr(network.socket, "getaddrinfo", loopback_getaddrinfo)
        async with policy_async_client(follow_redirects=True) as client:
            for static_blocked in (
                "http://127.0.0.1/canary",
                "http://localhost/canary",
                "https://www.netflix.com/title/1",
            ):
                with pytest.raises(BlockedUrlError):
                    await client.get(static_blocked)
            assert calls["count"] == 0

            with pytest.raises(BlockedUrlError):
                await client.get("http://rebind.example/video.mp4")
        # Pinned async transport resolves DNS once at connect time instead of duplicating in the request hook.
        assert calls["count"] == 1

        connected_hosts: list[str] = []
        rebind_calls = {"count": 0}

        def rebinding_getaddrinfo(host, port, type=0):
            rebind_calls["count"] += 1
            ip = "93.184.216.34" if rebind_calls["count"] == 1 else "127.0.0.1"
            return _fake_addrinfo([ip], port)

        monkeypatch.setattr(network.socket, "getaddrinfo", rebinding_getaddrinfo)
        backend = _PinnedAsyncBackend()

        async def fake_inner_connect(host, port, timeout=None, local_address=None, socket_options=None):
            connected_hosts.append(host)
            return SimpleNamespace()

        monkeypatch.setattr(backend._inner, "connect_tcp", fake_inner_connect)
        await backend.connect_tcp("cdn.example", 443)
        assert connected_hosts == ["93.184.216.34"]
        assert rebind_calls["count"] == 1

        with pytest.raises(BlockedUrlError):
            await backend.connect_tcp("cdn.example", 443)
        assert connected_hosts == ["93.184.216.34"]
        assert rebind_calls["count"] == 2

        with pytest.raises(BlockedUrlError):
            await backend.connect_unix_socket("/tmp/test.sock")

    asyncio.run(scenario())


@pytest.mark.usefixtures("mock_public_dns")
def test_preview_blocks_loopback_redirect_and_never_hits_canary(monkeypatch, tmp_path, canary_server):
    store = JobStore(download_dir=tmp_path, cookie_upload_dir=tmp_path)
    limiter = CapacityLimiter(4)
    monkeypatch.setattr(preview, "STORE", store)
    monkeypatch.setattr(preview, "PREVIEW_ADMISSION", limiter)
    monkeypatch.setattr(preview, "PREVIEW_RATE", SlidingWindowRateLimiter(1000))
    monkeypatch.setattr(preview, "_ACTIVE_PREVIEWS", set())

    def redirect_to_canary(req: httpx.Request) -> httpx.Response:
        if str(req.url) == canary_server.url:
            canary_server.hits.append(req.url.path)
            return httpx.Response(200, content=b"CANARY_OK")
        return httpx.Response(302, headers={"Location": canary_server.url})

    monkeypatch.setattr(
        preview,
        "policy_async_client",
        lambda **kwargs: policy_async_client(transport=httpx.MockTransport(redirect_to_canary), **kwargs),
    )

    job = store.create(
        page_url="https://www.douyin.com/video/1234567890",
        title="Redirect test",
        ext="mp4",
        filesize=None,
        thumbnail=None,
        extractor="share-page",
        platform="Douyin",
        direct_url="https://media.test/redirect-to-canary",
    )

    with TestClient(fastapi_app) as client:
        resp = client.get("/api/preview", params={"job": job.id})
    assert resp.status_code in {403, 502}
    assert "CANARY_OK" not in resp.text
    assert canary_server.hits == []
    assert limiter.active == 0


@pytest.mark.parametrize(
    "content_type,body",
    [
        ("text/plain", b"CANARY_OK"),
        ("text/html; charset=utf-8", b"<html><body>internal admin</body></html>"),
        ("application/json", b'{"secret":"token"}'),
        ("application/octet-stream", b"CANARY_OK"),
        ("", b"<html>not media</html>"),
        ("", b""),
    ],
)
@pytest.mark.usefixtures("mock_public_dns")
def test_preview_rejects_non_media_upstream_with_502_and_zero_leaked_bytes(
    monkeypatch, tmp_path, content_type, body
):
    store = JobStore(download_dir=tmp_path, cookie_upload_dir=tmp_path)
    limiter = CapacityLimiter(4)
    monkeypatch.setattr(preview, "STORE", store)
    monkeypatch.setattr(preview, "PREVIEW_ADMISSION", limiter)
    monkeypatch.setattr(preview, "PREVIEW_RATE", SlidingWindowRateLimiter(1000))
    monkeypatch.setattr(preview, "_ACTIVE_PREVIEWS", set())

    headers = {"Content-Type": content_type} if content_type else {}
    monkeypatch.setattr(
        preview,
        "policy_async_client",
        lambda **kwargs: policy_async_client(
            transport=httpx.MockTransport(lambda req: httpx.Response(200, headers=headers, content=body)),
            **kwargs,
        ),
    )

    job = store.create(
        page_url="https://www.douyin.com/video/1234567890",
        title="Non-media test",
        ext="mp4",
        filesize=None,
        thumbnail=None,
        extractor="share-page",
        platform="Douyin",
        direct_url="https://media.test/not-a-video",
    )

    with TestClient(fastapi_app) as client:
        resp = client.get("/api/preview", params={"job": job.id})
    assert resp.status_code == 502
    assert b"CANARY_OK" not in resp.content
    assert b"internal admin" not in resp.content
    assert b"secret" not in resp.content
    assert limiter.active == 0


@pytest.mark.parametrize("range_header", ["bytes=0-0", "bytes=0-1", "bytes=0-9", "bytes=100-200"])
@pytest.mark.parametrize(
    "body",
    [
        b"<html><body>internal admin</body></html>",
        b'<?xml version="1.0"?><Error><Message>secret</Message></Error>',
        b'{"secret":"token"}',
        b'[{"secret":"token"}]',
        b'\xef\xbb\xbf  \n{"secret":"token"}',
    ],
)
@pytest.mark.usefixtures("mock_public_dns")
def test_preview_rejects_html_xml_json_on_short_probes_and_midstream_seeks_with_zero_leaked_bytes(
    monkeypatch, tmp_path, range_header, body
):
    store = JobStore(download_dir=tmp_path, cookie_upload_dir=tmp_path)
    limiter = CapacityLimiter(4)
    monkeypatch.setattr(preview, "STORE", store)
    monkeypatch.setattr(preview, "PREVIEW_ADMISSION", limiter)
    monkeypatch.setattr(preview, "PREVIEW_RATE", SlidingWindowRateLimiter(1000))
    monkeypatch.setattr(preview, "_ACTIVE_PREVIEWS", set())
    monkeypatch.setattr(preview, "_CLIENT", None)

    def handler(req: httpx.Request) -> httpx.Response:
        spec = req.headers["range"].removeprefix("bytes=")
        start_s, end_s = spec.split("-", 1)
        start, end = int(start_s), int(end_s)
        slice_len = min(len(body), end - start + 1)
        payload = body[:slice_len]
        actual_end = start + len(payload) - 1
        return httpx.Response(
            206,
            headers={
                "Content-Type": "application/octet-stream",
                "Content-Range": f"bytes {start}-{actual_end}/{actual_end + 100}",
                "Content-Length": str(len(payload)),
            },
            content=payload,
        )

    monkeypatch.setattr(
        preview,
        "policy_async_client",
        lambda **kwargs: policy_async_client(transport=httpx.MockTransport(handler), **kwargs),
    )

    job = store.create(
        page_url="https://www.douyin.com/video/1234567890",
        title="Range non-media test",
        ext="mp4",
        filesize=None,
        thumbnail=None,
        extractor="share-page",
        platform="Douyin",
        direct_url="https://media.test/not-a-video",
    )

    with TestClient(fastapi_app) as client:
        resp = client.get("/api/preview", params={"job": job.id}, headers={"Range": range_header})
    assert resp.status_code == 502
    for leaked in (b"internal admin", b"secret", b"token", b"<html>", b"<?xml"):
        assert leaked not in resp.content
    assert limiter.active == 0


@pytest.mark.usefixtures("mock_public_dns")
def test_media_validation_probe_raises_blocked_url_error_on_loopback_redirect(monkeypatch, canary_server):
    def redirect_to_canary(req: httpx.Request) -> httpx.Response:
        if str(req.url) == canary_server.url:
            canary_server.hits.append(req.url.path)
            return httpx.Response(200, content=b"CANARY_OK")
        return httpx.Response(302, headers={"Location": canary_server.url})

    monkeypatch.setattr(
        media_validation,
        "policy_client",
        lambda **kwargs: policy_client(transport=httpx.MockTransport(redirect_to_canary), **kwargs),
    )

    with cookie_scope(CookieOpts()):
        with pytest.raises(BlockedUrlError):
            media_validation._probe(
                "https://media.test/redirect",
                "https://www.douyin.com/video/1234567890",
                None,
            )
    assert canary_server.hits == []


def test_sharepage_strict_iesdouyin_hostname_and_curl_resolve_pinning(monkeypatch, canary_server):
    # 1. Verify curl_cffi redirect loop blocks loopback redirect and pins resolved IP via CURLOPT_RESOLVE.
    curl_calls: list[tuple[str, dict]] = []

    class FakeCurlOpt:
        RESOLVE = 10203

    class FakeCurlSession:
        def __init__(self, **kwargs):
            self.options = kwargs
            assert kwargs["trust_env"] is False

        def __enter__(self):
            return self

        def __exit__(self, *args):
            pass

        def get(self, url, **kwargs):
            return fake_curl_get(url, **self.options, **kwargs)

    monkeypatch.setitem(sys.modules, "curl_cffi", SimpleNamespace(requests=SimpleNamespace(Session=FakeCurlSession)))
    monkeypatch.setitem(sys.modules, "curl_cffi.const", SimpleNamespace(CurlOpt=FakeCurlOpt))

    def fail_httpx(request):
        raise httpx.ConnectError("force curl fallback", request=request)

    def fake_curl_get(url, **kwargs):
        curl_calls.append((url, kwargs))
        return SimpleNamespace(status_code=302, headers={"location": canary_server.url}, url=url, text="")

    monkeypatch.setattr(
        sharepage,
        "policy_client",
        lambda **kwargs: policy_client(transport=httpx.MockTransport(fail_httpx), **kwargs),
    )
    monkeypatch.setattr(
        network.socket,
        "getaddrinfo",
        lambda host, port, type=0: _fake_addrinfo(["93.184.216.34"], port),
    )

    with cookie_scope(CookieOpts()), pytest.raises(BlockedUrlError):
        sharepage._fetch("https://public.example/share", {})
    assert len(curl_calls) == 1
    assert curl_calls[0][1]["curl_options"] == {FakeCurlOpt.RESOLVE: ["public.example:443:93.184.216.34"]}
    assert canary_server.hits == []

    # 2. Verify _extract_douyin does not fetch lookalike URLs that merely contain "iesdouyin.com" in path.
    fetched: list[str] = []

    def fake_fetch(url, headers, timeout=8.0, client=None):
        fetched.append(url)
        if url == "https://v.douyin.com/short/":
            return SimpleNamespace(url="https://evil.example/iesdouyin.com/share/video/notid", text="<html></html>")
        return SimpleNamespace(url=url, text="<html></html>")

    monkeypatch.setattr(sharepage, "_fetch", fake_fetch)
    monkeypatch.setattr(sharepage, "_ensure_douyin_ttwid", lambda client, timeout=4.0: None)
    with cookie_scope(CookieOpts()):
        res = sharepage._extract_douyin("https://v.douyin.com/short/")
    assert res["ok"] is False
    assert all("evil.example" not in u for u in fetched)


@pytest.mark.usefixtures("mock_public_dns")
def test_douyin_browser_cookie_probe_uses_pinned_policy_on_each_hop(monkeypatch, canary_server):
    calls = []
    cookie_lookups = []
    mode = "blocked"

    def handler(req):
        calls.append((str(req.url), req.headers.get("cookie")))
        if str(req.url) == canary_server.url:
            canary_server.hits.append(req.url.path)
            return httpx.Response(200, content=b"CANARY_OK")
        if not req.headers.get("cookie"):
            return httpx.Response(403, content=b"needs browser session")
        if req.url.path == "/start":
            return httpx.Response(302, headers={"Location": "/hop2"})
        if mode == "blocked":
            return httpx.Response(302, headers={"Location": canary_server.url})
        return httpx.Response(206, headers={"Content-Type": "video/mp4"}, content=MP4)

    def cookies(urls):
        cookie_lookups.extend(urls)
        return [{"name": "browser", "value": "synthetic"}]

    monkeypatch.setattr(douyin_browser, "policy_client", lambda **kwargs: policy_client(
        transport=httpx.MockTransport(handler), **kwargs
    ))
    page = SimpleNamespace(context=SimpleNamespace(cookies=cookies))
    assert douyin_browser._verify(canary_server.url, page) is False
    assert calls == []
    assert douyin_browser._verify("https://media.test/start", page) is False
    assert calls == [
        ("https://media.test/start", None),
        ("https://media.test/start", "browser=synthetic"),
        ("https://media.test/hop2", "browser=synthetic"),
    ]
    assert canary_server.hits == []
    assert canary_server.url not in cookie_lookups
    calls.clear()
    mode = "allowed"
    assert douyin_browser._verify("https://media.test/start", page) is True
    assert calls[-1] == ("https://media.test/hop2", "browser=synthetic")


@pytest.mark.parametrize("tail, expected", [(b"34", b"1234"), (b"345", None)])
def test_playwright_route_bounds_stream_and_closes_response(monkeypatch, tail, expected):
    events = []
    closed = []

    class Chunks(httpx.SyncByteStream):
        def __iter__(self):
            yield b"12"
            yield tail
            if expected is None:
                pytest.fail("should stop at the first over-budget chunk")

        def close(self):
            closed.append(True)

    def handler(request):
        return httpx.Response(200, stream=Chunks())

    monkeypatch.setattr(network, "_PW_MAX_RESPONSE_BYTES", 4)
    monkeypatch.setattr(
        network,
        "policy_client",
        lambda **kwargs: policy_client(transport=httpx.MockTransport(handler), **kwargs),
    )
    route = SimpleNamespace(
        abort=lambda reason: events.append(("abort", reason)),
        fulfill=lambda **kwargs: events.append(("fulfill", kwargs["body"])),
    )
    enforce_playwright_route(route, SimpleNamespace(url="https://93.184.216.34/sample"))
    assert events == ([("abort", "failed")] if expected is None else [("fulfill", expected)])
    assert closed == [True]


def test_enforce_playwright_route_aborts_blocked_and_fulfills_allowed_via_pinned_client(monkeypatch):
    events: list[tuple[str, object]] = []
    seen_headers: list[dict[str, str]] = []

    def handler(req: httpx.Request) -> httpx.Response:
        seen_headers.append(dict(req.headers))
        return httpx.Response(
            200,
            headers=[
                ("Content-Type", "video/mp4"),
                ("Set-Cookie", "sid=1; Path=/"),
                ("Set-Cookie", "pref=hd; Path=/"),
                ("Content-Encoding", "gzip"),
            ],
            content=gzip.compress(MP4),
        )

    monkeypatch.setattr(
        network,
        "policy_client",
        lambda **kwargs: policy_client(transport=httpx.MockTransport(handler), **kwargs),
    )

    class FakeRoute:
        def abort(self, reason=None):
            events.append(("abort", reason))

        def continue_(self):
            events.append(("continue", None))

        def fulfill(self, **kwargs):
            events.append(("fulfill", kwargs))

    enforce_playwright_route(FakeRoute(), SimpleNamespace(url="http://127.0.0.1:8000/canary"))
    enforce_playwright_route(FakeRoute(), SimpleNamespace(url="http://169.254.169.254/latest/meta-data/"))
    enforce_playwright_route(FakeRoute(), SimpleNamespace(url="file:///canary"))
    enforce_playwright_route(
        FakeRoute(),
        SimpleNamespace(
            url="https://93.184.216.34/video.mp4",
            method="GET",
            headers={"Referer": "https://www.douyin.com/", "Cookie": "token=abc", "Host": "evil.override"},
        ),
    )

    assert [kind for kind, _ in events] == ["abort", "abort", "abort", "fulfill"]
    assert events[0] == ("abort", "blockedbyclient")
    assert events[1] == ("abort", "blockedbyclient")
    assert events[2] == ("abort", "blockedbyclient")
    fulfilled = events[3][1]
    assert fulfilled["status"] == 200
    assert fulfilled["body"] == MP4
    assert fulfilled["headers"]["content-type"] == "video/mp4"
    assert fulfilled["headers"]["set-cookie"] == "sid=1; Path=/\npref=hd; Path=/"
    assert "content-encoding" not in fulfilled["headers"]
    assert seen_headers[0]["referer"] == "https://www.douyin.com/"
    assert seen_headers[0]["cookie"] == "token=abc"
    assert seen_headers[0]["host"] == "93.184.216.34"


@pytest.mark.usefixtures("mock_public_dns")
def test_enforce_playwright_route_blocks_loopback_redirect_and_scopes_cookies(monkeypatch, canary_server):
    events: list[tuple[str, object]] = []
    seen_requests: list[tuple[str, str | None]] = []
    cookie_lookups: list[str] = []

    def handler(req: httpx.Request) -> httpx.Response:
        seen_requests.append((str(req.url), req.headers.get("cookie")))
        if str(req.url) == canary_server.url:
            canary_server.hits.append(req.url.path)
            return httpx.Response(200, content=b"CANARY_OK")
        if req.url.path == "/redirect-to-canary":
            return httpx.Response(302, headers={"Location": canary_server.url})
        if req.url.path == "/redirect-public":
            return httpx.Response(302, headers={"Location": "https://other.example/final"})
        return httpx.Response(200, headers={"Content-Type": "text/plain"}, content=b"ok")

    monkeypatch.setattr(
        network,
        "policy_client",
        lambda **kwargs: policy_client(transport=httpx.MockTransport(handler), **kwargs),
    )

    class FakeContext:
        def cookies(self, urls):
            cookie_lookups.extend(urls)
            if any("start.example" in u for u in urls):
                return [{"name": "session", "value": "start-only"}]
            return []

    class FakeRoute:
        def abort(self, reason=None):
            events.append(("abort", reason))

        def continue_(self):
            events.append(("continue", None))

        def fulfill(self, **kwargs):
            events.append(("fulfill", kwargs))

    ctx = FakeContext()
    enforce_playwright_route(
        FakeRoute(),
        SimpleNamespace(url="https://start.example/redirect-to-canary", method="GET", headers={}),
        context=ctx,
    )
    assert events == [("abort", "blockedbyclient")]
    assert canary_server.hits == []
    assert canary_server.url not in cookie_lookups

    events.clear()
    seen_requests.clear()
    enforce_playwright_route(
        FakeRoute(),
        SimpleNamespace(url="https://start.example/redirect-public", method="GET", headers={}),
        context=ctx,
    )
    assert [kind for kind, _ in events] == ["fulfill"]
    assert seen_requests == [
        ("https://start.example/redirect-public", "session=start-only"),
        ("https://other.example/final", None),
    ]


def test_enforce_playwright_route_blocks_dns_rebinding_without_continue(monkeypatch):
    calls = {"count": 0}
    events: list[tuple[str, object]] = []

    def loopback_getaddrinfo(host, port, type=0):
        calls["count"] += 1
        # Single connect-time DNS resolution in _PinnedSyncBackend.connect_tcp resolves to loopback.
        return _fake_addrinfo(["127.0.0.1"], port)

    monkeypatch.setattr(network.socket, "getaddrinfo", loopback_getaddrinfo)

    class FakeRoute:
        def abort(self, reason=None):
            events.append(("abort", reason))

        def continue_(self):
            events.append(("continue", None))

        def fulfill(self, **kwargs):
            events.append(("fulfill", kwargs))

    enforce_playwright_route(FakeRoute(), SimpleNamespace(url="http://rebind.example/video.mp4"))
    assert events == [("abort", "blockedbyclient")]
    assert calls["count"] == 1


def test_configure_playwright_context_registers_http_and_blocks_websockets():
    registered: dict[str, object] = {}

    class FakeContext:
        def route(self, pattern, handler):
            registered["route"] = (pattern, handler)

        def route_web_socket(self, pattern, handler):
            registered["ws"] = (pattern, handler)

    ctx = FakeContext()
    configure_playwright_context(ctx)
    assert registered["route"][0] == "**/*"
    assert registered["ws"] == ("**/*", enforce_playwright_websocket)

    ws_events: list[tuple[str, object]] = []

    class FakeWebSocketRoute:
        def __init__(self, url: str):
            self.url = url

        def close(self, **kwargs):
            ws_events.append(("close", self.url, kwargs))

        def connect_to_server(self):
            ws_events.append(("connect", self.url, {}))

    enforce_playwright_websocket(FakeWebSocketRoute("ws://127.0.0.1:18080/ws-canary"))
    enforce_playwright_websocket(FakeWebSocketRoute("wss://example.com/socket"))
    assert [e[0] for e in ws_events] == ["close", "close"]
    assert all(e[0] != "connect" for e in ws_events)


def test_chromium_sandbox_enabled_by_default_and_no_sandbox_requires_opt_in(monkeypatch, caplog):
    monkeypatch.delenv(douyin_browser.CHROME_NO_SANDBOX_ENV, raising=False)
    assert "--no-sandbox" not in douyin_browser.CHROME_ARGS
    assert "--no-sandbox" not in douyin_browser._chrome_launch_args()

    launched_calls: list[dict[str, object]] = []

    class FakeChromium:
        def launch(self, **kwargs):
            launched_calls.append(dict(kwargs))
            return SimpleNamespace(close=lambda: None)

    douyin_browser._launch_browser(SimpleNamespace(chromium=FakeChromium()))
    assert len(launched_calls) == 1
    assert "--no-sandbox" not in launched_calls[0]["args"]
    assert launched_calls[0]["chromium_sandbox"] is True

    # Explicit opt-in enables --no-sandbox without mutating CHROME_ARGS.
    monkeypatch.setenv(douyin_browser.CHROME_NO_SANDBOX_ENV, "1")
    opt_in_args = douyin_browser._chrome_launch_args()
    assert "--no-sandbox" in opt_in_args
    assert "--no-sandbox" not in douyin_browser.CHROME_ARGS

    launched_calls.clear()
    douyin_browser._launch_browser(SimpleNamespace(chromium=FakeChromium()))
    assert "--no-sandbox" in launched_calls[0]["args"]
    assert launched_calls[0]["chromium_sandbox"] is False

    # When sandboxed launch fails, log a clear hint pointing to the opt-in env var.
    monkeypatch.delenv(douyin_browser.CHROME_NO_SANDBOX_ENV, raising=False)
    caplog.set_level(logging.WARNING, logger="video_extractor")

    class FailingChromium:
        def launch(self, **kwargs):
            raise RuntimeError("No usable sandbox!")

    with pytest.raises(RuntimeError, match="No usable sandbox"):
        douyin_browser._launch_browser(SimpleNamespace(chromium=FailingChromium()))
    assert douyin_browser.CHROME_NO_SANDBOX_ENV in caplog.text
    assert "--no-sandbox" in caplog.text


# ---------------------------------------------------------------------------
# yt-dlp extractor policy, request handler, and validating egress proxy tests
# ---------------------------------------------------------------------------

def _start_loopback_canary():
    """Start a real local HTTPServer on 127.0.0.1:0 recording all hit paths."""
    from http.server import BaseHTTPRequestHandler, HTTPServer
    import threading

    hits: list[str] = []

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            hits.append(self.path)
            body = b"CANARY_OK"
            self.send_response(200)
            self.send_header("Content-Type", "text/plain")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, format, *args):
            pass

    server = HTTPServer(("127.0.0.1", 0), Handler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server, port, hits


def test_ytdlp_opts_restricts_extractors_disables_file_urls_and_whitelists_ffmpeg_protocols():
    import yt_dlp
    from app.engines.ytdlp import ALLOWED_EXTRACTORS, _PolicyHttpxRH, _install_policy_request_handler, _ydl_opts

    opts = _ydl_opts("https://www.reddit.com/r/example/comments/abc123/test_post/")
    assert opts["allowed_extractors"] == list(ALLOWED_EXTRACTORS)
    lowered = {name.lower() for name in opts["allowed_extractors"]}
    assert "generic" not in lowered
    assert "default" not in lowered
    assert opts["enable_file_urls"] is False
    assert opts["hls_prefer_native"] is True
    ffmpeg_args = opts["external_downloader_args"]["ffmpeg_i"]
    assert "-protocol_whitelist" in ffmpeg_args
    wl = ffmpeg_args[ffmpeg_args.index("-protocol_whitelist") + 1]
    assert "file" not in wl.split(",")
    assert set(wl.split(",")).issubset({"http", "https", "tcp", "tls", "crypto"})

    with yt_dlp.YoutubeDL(opts) as ydl:
        _install_policy_request_handler(ydl)
        loaded_names = {ie.IE_NAME.lower() for ie in ydl._ies.values()}
        assert "generic" not in loaded_names
        assert "reddit" in loaded_names
        assert list(ydl._request_director.handlers.keys()) == [_PolicyHttpxRH.RH_KEY]


@pytest.mark.usefixtures("mock_public_dns")
def test_ytdlp_reddit_ie_delegation_blocks_loopback_canary_via_api_parse(monkeypatch):
    import json
    from app import extract
    from app.engines import ytdlp as ytdlp_mod
    from app.engines.ytdlp import YtDlpEngine, _install_policy_request_handler, _ydl_opts
    import yt_dlp
    from yt_dlp.networking.exceptions import RequestError

    server, port, hits = _start_loopback_canary()
    canary_url = f"http://127.0.0.1:{port}/policy-check-canary"
    reddit_post_url = "https://www.reddit.com/r/example/comments/abc123/test_post/"
    synthetic_reddit = [
        {
            "kind": "Listing",
            "data": {
                "children": [
                    {
                        "kind": "t3",
                        "data": {
                            "id": "abc123",
                            "title": "Synthetic Reddit Link Post",
                            "url": canary_url,
                            "is_video": False,
                            "domain": f"127.0.0.1:{port}",
                            "permalink": "/r/example/comments/abc123/test_post/",
                            "created_utc": 1700000000,
                            "author": "tester",
                            "subreddit": "example",
                        },
                    }
                ]
            },
        }
    ]

    def reddit_transport(req: httpx.Request) -> httpx.Response:
        if "reddit.com" in str(req.url):
            return httpx.Response(
                200,
                headers={"Content-Type": "application/json"},
                content=json.dumps(synthetic_reddit).encode("utf-8"),
            )
        raise AssertionError(f"Unexpected outbound request to {req.url}")

    async def run_in_process(fn, *args, timeout=None, cookie_opts=None, **kwargs):
        return fn(*args, **kwargs)

    monkeypatch.setenv("VIDEO_EXTRACTOR_ALLOWED_HOSTS", "127.0.0.1,testserver")
    monkeypatch.setattr(extract.EXTRACT_PROCESS_WORK, "run", run_in_process)
    monkeypatch.setattr(extract, "get_engines", lambda: [YtDlpEngine()])
    monkeypatch.setattr(
        ytdlp_mod,
        "policy_client",
        lambda **kwargs: policy_client(transport=httpx.MockTransport(reddit_transport), **kwargs),
    )

    try:
        with TestClient(fastapi_app) as client:
            resp = client.post(
                "/api/parse",
                json={"url": reddit_post_url},
                headers={"Host": "127.0.0.1:8787"},
            )
        assert hits == []
        data = resp.json()
        assert data.get("ok") is False
        assert "CANARY_OK" not in resp.text

        # Direct urlopen through _PolicyHttpxRH must also block loopback and file:// URLs.
        with yt_dlp.YoutubeDL(_ydl_opts(reddit_post_url)) as ydl:
            _install_policy_request_handler(ydl)
            with pytest.raises(RequestError):
                ydl.urlopen(canary_url)
            with pytest.raises(RequestError):
                ydl.urlopen("http://169.254.169.254/latest/meta-data/")
            with pytest.raises(RequestError):
                ydl.urlopen("file:///etc/passwd")
        assert hits == []
    finally:
        server.shutdown()
        server.server_close()


@pytest.mark.usefixtures("mock_public_dns")
def test_ytdlp_download_to_blocks_loopback_redirects_and_uses_subprocess_proxy_env(monkeypatch, tmp_path):
    import json
    import os
    from app.egress_proxy import get_egress_proxy
    from app.engines import ytdlp as ytdlp_mod
    from app.engines.ytdlp import YtDlpEngine
    import yt_dlp
    from yt_dlp.networking.exceptions import RequestError

    server, port, hits = _start_loopback_canary()
    canary_url = f"http://127.0.0.1:{port}/redirect-canary"
    seen_opts: dict = {}

    def redirect_transport(req: httpx.Request) -> httpx.Response:
        if req.url.host == "127.0.0.1":
            raise AssertionError("policy_client must block redirect before transport")
        return httpx.Response(302, headers={"Location": canary_url})

    monkeypatch.setattr(
        ytdlp_mod,
        "policy_client",
        lambda **kwargs: policy_client(transport=httpx.MockTransport(redirect_transport), **kwargs),
    )
    monkeypatch.setenv("HTTP_PROXY", "http://poison.example:3128")
    monkeypatch.setenv("HTTPS_PROXY", "http://poison.example:3128")
    monkeypatch.setenv("ALL_PROXY", "socks5://poison.example:1080")
    monkeypatch.setenv("SOCKS_PROXY", "socks5://poison.example:1080")
    monkeypatch.setenv("socks_proxy", "socks5://poison.example:1080")
    monkeypatch.setenv("NO_PROXY", "127.0.0.1,localhost,*")

    try:
        proxy = get_egress_proxy()
        outtmpl = str(tmp_path / "video.%(ext)s")

        # 1. Production path runs yt-dlp in an isolated subprocess with proxy_subprocess_env
        #    and NEVER mutates process-global os.environ.
        subproc_calls: list[dict] = []

        def fake_subprocess_run(cmd, **kwargs):
            # Parent process os.environ must NOT be mutated while subprocess runs.
            assert os.environ.get("HTTP_PROXY") == "http://poison.example:3128"
            assert os.environ.get("NO_PROXY") == "127.0.0.1,localhost,*"
            subproc_calls.append({"cmd": cmd, "env": kwargs.get("env") or {}, "input": kwargs.get("input")})
            return SimpleNamespace(
                stdout=json.dumps({"ok": True, "result": str(tmp_path / "video.mp4")}) + "\n",
                stderr="",
                returncode=0,
            )

        monkeypatch.setattr(ytdlp_mod.subprocess, "run", fake_subprocess_run)
        res = YtDlpEngine().download_to(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            outtmpl,
            max_bytes=1024 * 1024,
            max_seconds=30.0,
        )
        assert res == str(tmp_path / "video.mp4")
        assert len(subproc_calls) == 1
        assert subproc_calls[0]["cmd"][-2:] == ["-m", "app.engines.ytdlp"]
        child_env = subproc_calls[0]["env"]
        assert child_env["HTTP_PROXY"] == proxy.proxy_url
        assert child_env["HTTPS_PROXY"] == proxy.proxy_url
        assert child_env["ALL_PROXY"] == proxy.proxy_url
        assert child_env["NO_PROXY"] == ""
        assert child_env["no_proxy"] == ""
        assert "SOCKS_PROXY" not in child_env
        assert "socks_proxy" not in child_env
        assert os.environ.get("HTTP_PROXY") == "http://poison.example:3128"
        assert os.environ.get("NO_PROXY") == "127.0.0.1,localhost,*"

        # 2. In-process download path blocks loopback redirects via _PolicyHttpxRH
        #    and does not mutate process-global os.environ.
        def fake_extract_info(self, url, download=True, **_kwargs):
            seen_opts.update(self.params)
            assert os.environ.get("HTTP_PROXY") == "http://poison.example:3128"
            assert os.environ.get("NO_PROXY") == "127.0.0.1,localhost,*"
            self.urlopen("https://cdn.example/video.m3u8")
            return {}

        monkeypatch.setattr(yt_dlp.YoutubeDL, "extract_info", fake_extract_info)
        with pytest.raises(RequestError):
            YtDlpEngine().download_to(
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                outtmpl,
                max_bytes=1024 * 1024,
                max_seconds=30.0,
            )
        assert hits == []
        assert seen_opts.get("proxy") == proxy.proxy_url
        assert os.environ.get("HTTP_PROXY") == "http://poison.example:3128"
        assert os.environ.get("NO_PROXY") == "127.0.0.1,localhost,*"
    finally:
        server.shutdown()
        server.server_close()


def test_validating_egress_proxy_enforces_auth_policy_and_ip_pinning(monkeypatch):
    import base64
    from app import egress_proxy
    from app.egress_proxy import ValidatingEgressProxy

    server, port, hits = _start_loopback_canary()
    orig_create_connection = socket.create_connection
    orig_getaddrinfo = socket.getaddrinfo

    def raw_proxy_request(proxy_host: str, proxy_port: int, request_bytes: bytes) -> str:
        with orig_create_connection((proxy_host, proxy_port), timeout=5.0) as sock:
            sock.sendall(request_bytes)
            chunks = []
            while True:
                data = sock.recv(4096)
                if not data:
                    break
                chunks.append(data)
        return b"".join(chunks).decode("iso-8859-1", errors="replace")

    try:
        with ValidatingEgressProxy() as proxy:
            assert proxy.host == "127.0.0.1"
            assert proxy.port > 0
            assert len(proxy.password) >= 16

            # 1. Missing or wrong auth -> 407 before any connection.
            resp_no_auth = raw_proxy_request(
                proxy.host,
                proxy.port,
                f"GET http://127.0.0.1:{port}/no-auth HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\n\r\n".encode(),
            )
            assert resp_no_auth.startswith("HTTP/1.1 407 ")

            bad_tok = base64.b64encode(b"veproxy:wrong-token").decode("ascii")
            resp_bad_auth = raw_proxy_request(
                proxy.host,
                proxy.port,
                (
                    f"CONNECT 127.0.0.1:{port} HTTP/1.1\r\n"
                    f"Host: 127.0.0.1:{port}\r\n"
                    f"Proxy-Authorization: Basic {bad_tok}\r\n\r\n"
                ).encode(),
            )
            assert resp_bad_auth.startswith("HTTP/1.1 407 ")

            # 2. Valid auth against loopback, metadata, RFC1918, non-HTTP schemes -> 403.
            good_tok = base64.b64encode(f"{proxy.username}:{proxy.password}".encode()).decode("ascii")
            blocked_http_targets = [
                f"http://127.0.0.1:{port}/canary",
                "http://169.254.169.254/latest/meta-data/",
                "http://10.0.0.1/internal",
                "http://localhost/admin",
                "file:///etc/passwd",
                "ftp://93.184.216.34/video.mp4",
            ]
            for target in blocked_http_targets:
                resp = raw_proxy_request(
                    proxy.host,
                    proxy.port,
                    (
                        f"GET {target} HTTP/1.1\r\n"
                        f"Host: target.invalid\r\n"
                        f"Proxy-Authorization: Basic {good_tok}\r\n\r\n"
                    ).encode(),
                )
                assert resp.startswith("HTTP/1.1 403 "), f"Expected 403 for {target}, got {resp[:40]!r}"

            for authority in (f"127.0.0.1:{port}", "169.254.169.254:443", "10.0.0.1:443", "localhost:443"):
                resp = raw_proxy_request(
                    proxy.host,
                    proxy.port,
                    (
                        f"CONNECT {authority} HTTP/1.1\r\n"
                        f"Host: {authority}\r\n"
                        f"Proxy-Authorization: Basic {good_tok}\r\n\r\n"
                    ).encode(),
                )
                assert resp.startswith("HTTP/1.1 403 "), f"Expected 403 for CONNECT {authority}, got {resp[:40]!r}"

            # 3. DNS rebinding / private DNS answer -> 403.
            def rebind_getaddrinfo(host, p, *args, **kwargs):
                if host == "127.0.0.1":
                    return orig_getaddrinfo(host, p, *args, **kwargs)
                return _fake_addrinfo(["127.0.0.1"], p)

            monkeypatch.setattr(network.socket, "getaddrinfo", rebind_getaddrinfo)
            resp_rebind = raw_proxy_request(
                proxy.host,
                proxy.port,
                (
                    "CONNECT rebind.example:443 HTTP/1.1\r\n"
                    "Host: rebind.example:443\r\n"
                    f"Proxy-Authorization: Basic {good_tok}\r\n\r\n"
                ).encode(),
            )
            assert resp_rebind.startswith("HTTP/1.1 403 ")
            assert hits == []

            # 4. Verify connect-time IP pinning connects to validated IP literal, not hostname.
            connected_addrs: list[tuple[str, int]] = []

            def public_getaddrinfo(host, p, *args, **kwargs):
                if host == "127.0.0.1":
                    return orig_getaddrinfo(host, p, *args, **kwargs)
                return _fake_addrinfo(["93.184.216.34"], p)

            monkeypatch.setattr(network.socket, "getaddrinfo", public_getaddrinfo)

            def fake_connect_pinned(ips, p, timeout):
                for ip in ips:
                    connected_addrs.append((ip, p))
                raise OSError("synthetic connect stop")

            monkeypatch.setattr(egress_proxy, "_connect_pinned_ip", fake_connect_pinned)
            resp_pinned = raw_proxy_request(
                proxy.host,
                proxy.port,
                (
                    "CONNECT public.example:443 HTTP/1.1\r\n"
                    "Host: public.example:443\r\n"
                    f"Proxy-Authorization: Basic {good_tok}\r\n\r\n"
                ).encode(),
            )
            assert resp_pinned.startswith("HTTP/1.1 502 ")
            assert connected_addrs == [("93.184.216.34", 443)]
    finally:
        server.shutdown()
        server.server_close()


def test_opaque_engines_enforce_validating_egress_proxy_and_override_env(monkeypatch, tmp_path):
    import hashlib
    import os
    import subprocess
    from types import ModuleType
    from app.egress_proxy import get_egress_proxy
    from app.engines import lux, videofetch_engine, youget

    server, port, hits = _start_loopback_canary()
    canary_url = f"http://127.0.0.1:{port}/opaque-canary"
    real_subprocess_run = subprocess.run

    monkeypatch.setenv("HTTP_PROXY", "http://poison.example:3128")
    monkeypatch.setenv("HTTPS_PROXY", "http://poison.example:3128")
    monkeypatch.setenv("ALL_PROXY", "socks5://poison.example:1080")
    monkeypatch.setenv("NO_PROXY", "127.0.0.1,localhost,*")

    proxy = get_egress_proxy()

    try:
        # 1. YouGetEngine passes sanitized proxy env and real subprocess cannot reach loopback canary.
        youget_envs: list[dict[str, str]] = []

        def fake_youget_run(args, **kwargs):
            env = kwargs.get("env") or {}
            youget_envs.append(env)
            # Execute a real Python subprocess with this exact env attempting to reach canary_url.
            probe = real_subprocess_run(
                [
                    sys.executable,
                    "-c",
                    (
                        "import urllib.request, urllib.error, sys\n"
                        f"try:\n"
                        f"    urllib.request.urlopen({canary_url!r}, timeout=5)\n"
                        f"    sys.exit(0)\n"
                        f"except urllib.error.HTTPError as e:\n"
                        f"    print(e.code)\n"
                        f"    sys.exit(2 if e.code == 403 else 3)\n"
                    ),
                ],
                env=env,
                capture_output=True,
                text=True,
                timeout=10,
            )
            assert probe.returncode == 2, f"Expected proxy 403, got rc={probe.returncode} out={probe.stdout!r} err={probe.stderr!r}"
            return SimpleNamespace(stdout="", stderr="blocked by proxy", returncode=1)

        monkeypatch.setattr(youget.subprocess, "run", fake_youget_run)
        monkeypatch.setattr(
            network.socket,
            "getaddrinfo",
            lambda host, p, *args, **kwargs: _fake_addrinfo(["93.184.216.34"], p),
        )

        yg_res = youget.YouGetEngine().extract("https://www.bilibili.com/video/BV1xx411c7mD")
        assert yg_res["ok"] is False
        assert len(youget_envs) == 1
        assert youget_envs[0]["HTTP_PROXY"] == proxy.proxy_url
        assert youget_envs[0]["HTTPS_PROXY"] == proxy.proxy_url
        assert youget_envs[0]["ALL_PROXY"] == proxy.proxy_url
        assert youget_envs[0]["NO_PROXY"] == ""
        assert youget_envs[0]["no_proxy"] == ""
        assert hits == []

        # Direct loopback URL is rejected before spawning you-get.
        yg_blocked = youget.YouGetEngine().extract(canary_url)
        assert yg_blocked["ok"] is False
        assert len(youget_envs) == 1

        # 2. LuxEngine passes sanitized proxy env and blocks loopback URLs before execution.
        local_lux = tmp_path / lux.lux_bin_name()
        lux_bytes = b"lux-stub-binary"
        local_lux.write_bytes(lux_bytes)
        if sys.platform != "win32":
            local_lux.chmod(0o755)
        monkeypatch.setattr(lux, "lux_bin_path", lambda: local_lux)
        monkeypatch.setenv(lux.LUX_SHA256_ENV, hashlib.sha256(lux_bytes).hexdigest())

        lux_envs: list[dict[str, str]] = []

        def fake_lux_run(args, **kwargs):
            lux_envs.append(kwargs.get("env") or {})
            return SimpleNamespace(stdout="", stderr="blocked", returncode=1)

        monkeypatch.setattr(lux.subprocess, "run", fake_lux_run)
        lux.LuxEngine().extract("https://www.douyin.com/video/7321000000000000001")
        assert len(lux_envs) == 1
        assert lux_envs[0]["HTTP_PROXY"] == proxy.proxy_url
        assert lux_envs[0]["HTTPS_PROXY"] == proxy.proxy_url
        assert lux_envs[0]["ALL_PROXY"] == proxy.proxy_url
        assert lux_envs[0]["NO_PROXY"] == ""
        assert lux_envs[0]["no_proxy"] == ""

        lux_blocked = lux.LuxEngine().extract(canary_url)
        assert lux_blocked["ok"] is False
        assert len(lux_envs) == 1

        # 3. VideofetchEngine runs in an isolated subprocess with proxy_subprocess_env (no os.environ mutation)
        #    and sets session.proxies + trust_env=False (fail closed).
        vf_subproc_envs: list[dict[str, str]] = []

        def fake_vf_subprocess_run(cmd, **kwargs):
            env = kwargs.get("env") or {}
            vf_subproc_envs.append(env)
            assert os.environ.get("HTTP_PROXY") == "http://poison.example:3128"
            assert os.environ.get("NO_PROXY") == "127.0.0.1,localhost,*"
            return SimpleNamespace(
                stdout=json.dumps({"ok": False, "error": "blocked in subprocess"}) + "\n",
                stderr="",
                returncode=0,
            )

        monkeypatch.setattr(videofetch_engine.subprocess, "run", fake_vf_subprocess_run)
        vf_sub_res = videofetch_engine.VideofetchEngine().extract("https://www.bilibili.com/video/BV1xx411c7mD")
        assert vf_sub_res["ok"] is False
        assert len(vf_subproc_envs) == 1
        assert vf_subproc_envs[0]["HTTP_PROXY"] == proxy.proxy_url
        assert vf_subproc_envs[0]["HTTPS_PROXY"] == proxy.proxy_url
        assert vf_subproc_envs[0]["ALL_PROXY"] == proxy.proxy_url
        assert vf_subproc_envs[0]["NO_PROXY"] == ""
        assert vf_subproc_envs[0]["no_proxy"] == ""

        # In-process Kuaishou stub sets session.proxies + trust_env=False without mutating os.environ.
        vf_seen: dict = {}

        class StubKuaishou:
            def __init__(self, **kwargs):
                self.session = SimpleNamespace(proxies={}, trust_env=True)

            def _parsefromurlusingrequests(self, page, request_overrides=None):
                vf_seen["parent_env_http"] = os.environ.get("HTTP_PROXY")
                vf_seen["parent_env_no_proxy"] = os.environ.get("NO_PROXY")
                vf_seen["overrides"] = request_overrides
                vf_seen["session_proxies"] = dict(self.session.proxies)
                vf_seen["trust_env"] = self.session.trust_env
                return []

        videodl_mod = ModuleType("videodl")
        modules_mod = ModuleType("videodl.modules")
        sources_mod = ModuleType("videodl.modules.sources")
        kuaishou_mod = ModuleType("videodl.modules.sources.kuaishou")
        kuaishou_mod.KuaishouVideoClient = StubKuaishou
        monkeypatch.setitem(sys.modules, "videodl", videodl_mod)
        monkeypatch.setitem(sys.modules, "videodl.modules", modules_mod)
        monkeypatch.setitem(sys.modules, "videodl.modules.sources", sources_mod)
        monkeypatch.setitem(sys.modules, "videodl.modules.sources.kuaishou", kuaishou_mod)

        videofetch_engine.VideofetchEngine().extract("https://www.kuaishou.com/short-video/3x1234567890")
        assert vf_seen["parent_env_http"] == "http://poison.example:3128"
        assert vf_seen["parent_env_no_proxy"] == "127.0.0.1,localhost,*"
        assert vf_seen["overrides"]["proxies"] == {"http": proxy.proxy_url, "https": proxy.proxy_url}
        assert vf_seen["session_proxies"] == {"http": proxy.proxy_url, "https": proxy.proxy_url}
        assert vf_seen["trust_env"] is False

        # _configure_session_proxies must fail closed on missing proxies or assignment errors.
        with pytest.raises(RuntimeError):
            videofetch_engine._configure_session_proxies(SimpleNamespace(session=object()), proxy.proxy_url)

        class BrokenSession:
            @property
            def proxies(self):
                return None

            @proxies.setter
            def proxies(self, _val):
                raise PermissionError("read-only proxies")

        with pytest.raises(PermissionError):
            videofetch_engine._configure_session_proxies(SimpleNamespace(session=BrokenSession()), proxy.proxy_url)

        vf_blocked = videofetch_engine.VideofetchEngine().extract(canary_url)
        assert vf_blocked["ok"] is False
        assert hits == []
    finally:
        server.shutdown()
        server.server_close()


def test_egress_proxy_no_scoped_env_and_strips_socks_proxy():
    from app import egress_proxy

    assert not hasattr(egress_proxy, "scoped_proxy_env")
    env = egress_proxy.proxy_subprocess_env(
        "http://veproxy:tok@127.0.0.1:9999",
        base_env={
            "HTTP_PROXY": "http://bad:1",
            "HTTPS_PROXY": "http://bad:2",
            "ALL_PROXY": "socks5://bad:3",
            "NO_PROXY": "127.0.0.1,localhost",
            "FTP_PROXY": "http://bad:4",
            "SOCKS_PROXY": "socks5://bad:5",
            "socks_proxy": "socks5://bad:6",
            "PATH": "/usr/bin",
        },
    )
    assert env["HTTP_PROXY"] == "http://veproxy:tok@127.0.0.1:9999"
    assert env["HTTPS_PROXY"] == "http://veproxy:tok@127.0.0.1:9999"
    assert env["ALL_PROXY"] == "http://veproxy:tok@127.0.0.1:9999"
    assert env["NO_PROXY"] == ""
    assert env["no_proxy"] == ""
    assert "FTP_PROXY" not in env
    assert "SOCKS_PROXY" not in env
    assert "socks_proxy" not in env
    assert env["PATH"] == "/usr/bin"


def test_egress_proxy_midstream_error_does_not_inject_502(monkeypatch):
    import base64
    import struct
    import threading
    from app import egress_proxy
    from app.egress_proxy import ValidatingEgressProxy

    orig_create_connection = socket.create_connection

    # Local upstream server that sends HTTP 200 headers + partial body, then abruptly resets (RST).
    upstream_srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    upstream_srv.bind(("127.0.0.1", 0))
    upstream_srv.listen(4)
    upstream_port = upstream_srv.getsockname()[1]

    def serve_partial_then_rst():
        try:
            conn, _ = upstream_srv.accept()
            with conn:
                conn.settimeout(2.0)
                conn.recv(4096)
                conn.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\nPARTIAL_PAYLOAD")
                # Force TCP RST so proxy's upstream_sock.recv() raises ConnectionResetError (OSError).
                conn.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
        except OSError:
            pass

    t = threading.Thread(target=serve_partial_then_rst, daemon=True)
    t.start()

    monkeypatch.setattr(egress_proxy, "validate_and_resolve_url", lambda url, require_resolution=True: ["93.184.216.34"])
    monkeypatch.setattr(
        egress_proxy,
        "_connect_pinned_ip",
        lambda ips, port, timeout: orig_create_connection(("127.0.0.1", upstream_port), timeout=timeout),
    )

    try:
        with ValidatingEgressProxy() as proxy:
            tok = base64.b64encode(f"{proxy.username}:{proxy.password}".encode()).decode("ascii")
            with orig_create_connection((proxy.host, proxy.port), timeout=5.0) as sock:
                sock.sendall(
                    (
                        "GET http://public.example/stream HTTP/1.1\r\n"
                        "Host: public.example\r\n"
                        f"Proxy-Authorization: Basic {tok}\r\n\r\n"
                    ).encode()
                )
                chunks = []
                while True:
                    data = sock.recv(4096)
                    if not data:
                        break
                    chunks.append(data)
            raw = b"".join(chunks)
            assert raw.startswith(b"HTTP/1.1 200 OK\r\n")
            assert b"PARTIAL_PAYLOAD" in raw
            assert b"HTTP/1.1 502" not in raw
    finally:
        upstream_srv.close()
        t.join(timeout=2.0)


def test_egress_proxy_connect_leftover_and_http_parser_edge_cases(monkeypatch):
    import base64
    import threading
    from app import egress_proxy
    from app.egress_proxy import ValidatingEgressProxy

    orig_create_connection = socket.create_connection

    def raw_proxy_exchange(proxy_host: str, proxy_port: int, payload: bytes) -> bytes:
        with orig_create_connection((proxy_host, proxy_port), timeout=5.0) as sock:
            sock.sendall(payload)
            chunks = []
            while True:
                data = sock.recv(4096)
                if not data:
                    break
                chunks.append(data)
        return b"".join(chunks)

    with ValidatingEgressProxy() as proxy:
        tok = base64.b64encode(f"{proxy.username}:{proxy.password}".encode()).decode("ascii")

        # 1. Invalid URL port returns 400 Bad Request (not 502).
        for bad_target in ("http://93.184.216.34:99999/test", "http://93.184.216.34:abc/test"):
            resp = raw_proxy_exchange(
                proxy.host,
                proxy.port,
                (
                    f"GET {bad_target} HTTP/1.1\r\n"
                    "Host: 93.184.216.34\r\n"
                    f"Proxy-Authorization: Basic {tok}\r\n\r\n"
                ).encode("iso-8859-1"),
            )
            assert resp.startswith(b"HTTP/1.1 400 "), f"Expected 400 for {bad_target}, got {resp[:40]!r}"

        # 2. Non-ASCII digit Content-Length returns 400.
        resp_unicode_cl = raw_proxy_exchange(
            proxy.host,
            proxy.port,
            (
                "POST http://93.184.216.34/upload HTTP/1.1\r\n"
                "Host: 93.184.216.34\r\n"
                "Content-Length: \xb2\r\n"
                f"Proxy-Authorization: Basic {tok}\r\n\r\n"
            ).encode("iso-8859-1"),
        )
        assert resp_unicode_cl.startswith(b"HTTP/1.1 400 ")

        # 3. Conflicting Content-Length + Transfer-Encoding returns 400.
        resp_conflict_te = raw_proxy_exchange(
            proxy.host,
            proxy.port,
            (
                "POST http://93.184.216.34/upload HTTP/1.1\r\n"
                "Host: 93.184.216.34\r\n"
                "Content-Length: 5\r\n"
                "Transfer-Encoding: chunked\r\n"
                f"Proxy-Authorization: Basic {tok}\r\n\r\n"
            ).encode("iso-8859-1"),
        )
        assert resp_conflict_te.startswith(b"HTTP/1.1 400 ")

        # 4. Duplicate conflicting Content-Length headers return 400.
        resp_dup_cl = raw_proxy_exchange(
            proxy.host,
            proxy.port,
            (
                "POST http://93.184.216.34/upload HTTP/1.1\r\n"
                "Host: 93.184.216.34\r\n"
                "Content-Length: 5\r\n"
                "Content-Length: 10\r\n"
                f"Proxy-Authorization: Basic {tok}\r\n\r\n"
            ).encode("iso-8859-1"),
        )
        assert resp_dup_cl.startswith(b"HTTP/1.1 400 ")

        # 5. CONNECT forwards pipelined leftover bytes sent immediately after \r\n\r\n.
        connect_received: list[bytes] = []
        echo_srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        echo_srv.bind(("127.0.0.1", 0))
        echo_srv.listen(4)
        echo_port = echo_srv.getsockname()[1]

        def serve_connect_echo():
            try:
                conn, _ = echo_srv.accept()
                with conn:
                    conn.settimeout(2.0)
                    data = conn.recv(4096)
                    connect_received.append(data)
                    conn.sendall(b"ECHO:" + data)
            except OSError:
                pass

        t_conn = threading.Thread(target=serve_connect_echo, daemon=True)
        t_conn.start()

        monkeypatch.setattr(egress_proxy, "validate_and_resolve_url", lambda url, require_resolution=True: ["93.184.216.34"])
        monkeypatch.setattr(
            egress_proxy,
            "_connect_pinned_ip",
            lambda ips, port, timeout: orig_create_connection(("127.0.0.1", echo_port), timeout=timeout),
        )
        try:
            pipelined = (
                "CONNECT public.example:443 HTTP/1.1\r\n"
                "Host: public.example:443\r\n"
                f"Proxy-Authorization: Basic {tok}\r\n\r\n"
                "PIPELINED_TLS_HELLO"
            ).encode("ascii")
            resp_connect = raw_proxy_exchange(proxy.host, proxy.port, pipelined)
            assert resp_connect.startswith(b"HTTP/1.1 200 Connection Established\r\n\r\n")
            assert b"ECHO:PIPELINED_TLS_HELLO" in resp_connect
            assert connect_received == [b"PIPELINED_TLS_HELLO"]
        finally:
            echo_srv.close()
            t_conn.join(timeout=2.0)

        # 6. _forward_chunked_body waits for full \r\n\r\n trailer terminator across TCP packets.
        chunked_received: list[bytes] = []
        chunked_srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        chunked_srv.bind(("127.0.0.1", 0))
        chunked_srv.listen(4)
        chunked_port = chunked_srv.getsockname()[1]

        def serve_chunked_upstream():
            try:
                conn, _ = chunked_srv.accept()
                with conn:
                    conn.settimeout(2.0)
                    buf = bytearray()
                    while b"X-Trailer-2: two\r\n\r\n" not in buf:
                        part = conn.recv(4096)
                        if not part:
                            break
                        buf.extend(part)
                    chunked_received.append(bytes(buf))
                    conn.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK")
            except OSError:
                pass

        t_chunk = threading.Thread(target=serve_chunked_upstream, daemon=True)
        t_chunk.start()
        monkeypatch.setattr(
            egress_proxy,
            "_connect_pinned_ip",
            lambda ips, port, timeout: orig_create_connection(("127.0.0.1", chunked_port), timeout=timeout),
        )
        try:
            with orig_create_connection((proxy.host, proxy.port), timeout=5.0) as sock:
                sock.sendall(
                    (
                        "POST http://public.example/chunked HTTP/1.1\r\n"
                        "Host: public.example\r\n"
                        "Transfer-Encoding: chunked\r\n"
                        f"Proxy-Authorization: Basic {tok}\r\n\r\n"
                        "5\r\nhello\r\n"
                        "0\r\nX-Trailer-1: one\r\n"
                    ).encode("ascii")
                )
                time.sleep(0.05)
                sock.sendall(b"X-Trailer-2: two\r\n\r\n")
                chunks = []
                while True:
                    data = sock.recv(4096)
                    if not data:
                        break
                    chunks.append(data)
            resp_chunked = b"".join(chunks)
            assert resp_chunked.endswith(b"\r\n\r\nOK")
            assert len(chunked_received) == 1
            assert b"5\r\nhello\r\n0\r\nX-Trailer-1: one\r\nX-Trailer-2: two\r\n\r\n" in chunked_received[0]
        finally:
            chunked_srv.close()
            t_chunk.join(timeout=2.0)


@pytest.mark.usefixtures("mock_public_dns")
def test_ytdlp_fail_closed_handler_wiring_and_4xx_5xx_client_cleanup(monkeypatch):
    from app.engines import ytdlp as ytdlp_mod
    from app.engines.ytdlp import (
        _MAX_ERROR_BODY_BYTES,
        _PolicyHttpxRH,
        _install_policy_request_handler,
        _ydl_opts,
    )
    import yt_dlp
    from yt_dlp.networking.exceptions import HTTPError

    # 1. _install_policy_request_handler fails closed if build_request_director is missing or miswired.
    with pytest.raises(RuntimeError, match="build_request_director"):
        _install_policy_request_handler(SimpleNamespace())

    with pytest.raises(RuntimeError, match="sole handler"):
        _install_policy_request_handler(
            SimpleNamespace(build_request_director=lambda *_a: SimpleNamespace(handlers={"other": object()}))
        )

    # 2. _PolicyHttpxRH._send eagerly buffers bounded 4xx/5xx bodies and closes both response and client.
    events: list[str] = []

    class TrackedStream(httpx.SyncByteStream):
        def __init__(self, payload: bytes) -> None:
            self._payload = payload

        def __iter__(self):
            yield self._payload

        def close(self) -> None:
            events.append("response_closed")

    class TrackingClient(httpx.Client):
        def close(self) -> None:
            events.append("client_closed")
            super().close()

    oversized_err = b"E" * (_MAX_ERROR_BODY_BYTES + 1024)

    def error_handler(_req: httpx.Request) -> httpx.Response:
        return httpx.Response(404, stream=TrackedStream(oversized_err))

    monkeypatch.setattr(
        ytdlp_mod,
        "policy_client",
        lambda **kwargs: TrackingClient(transport=httpx.MockTransport(error_handler), follow_redirects=True),
    )

    with yt_dlp.YoutubeDL(_ydl_opts("https://www.youtube.com/watch?v=dQw4w9WgXcQ")) as ydl:
        _install_policy_request_handler(ydl)
        with pytest.raises(HTTPError) as exc_info:
            ydl.urlopen("https://cdn.example/missing.mp4")
        assert "response_closed" in events
        assert "client_closed" not in events
        err_resp = exc_info.value.response
        assert err_resp.status == 404
        body = err_resp.read()
        assert len(body) == _MAX_ERROR_BODY_BYTES
        assert body == b"E" * _MAX_ERROR_BODY_BYTES
    assert "client_closed" in events

    # 3. Confirm hls_prefer_native=True keeps normal HLS downloads on yt-dlp's native HlsFD (not FFmpegFD).
    from yt_dlp.downloader import get_suitable_downloader

    with yt_dlp.YoutubeDL(_ydl_opts("https://www.youtube.com/watch?v=dQw4w9WgXcQ", download=True)) as ydl:
        dl_cls = get_suitable_downloader({"url": "https://cdn.example/index.m3u8", "protocol": "m3u8_native"}, ydl.params)
        assert dl_cls.__name__ == "HlsFD"


def test_blocked_result_url_deduplicates_repeated_urls_and_preserves_field_order(monkeypatch):
    dns_hosts: list[str] = []

    def counting_getaddrinfo(host, port, type=0):
        dns_hosts.append(host)
        return _fake_addrinfo(["93.184.216.34"], port)

    monkeypatch.setattr(network.socket, "getaddrinfo", counting_getaddrinfo)
    result = {
        "page_url": "https://page.example/video/1",
        "direct_url": "https://cdn.example/video.mp4",
        "preview_direct_url": "  https://cdn.example/video.mp4  ",
        "thumbnail": "https://cdn.example/video.mp4",
    }
    assert blocked_result_url(result) is None
    assert dns_hosts == ["page.example", "cdn.example"]

    # When multiple fields are invalid, the first field in canonical order must be reported.
    violation = blocked_result_url(
        {
            "page_url": "http://127.0.0.1/page",
            "direct_url": "http://169.254.169.254/latest/meta-data/",
            "thumbnail": "file:///etc/passwd",
        }
    )
    assert violation is not None
    assert violation[0] == "page_url"


def test_async_blocked_result_url_offloads_dns_and_parse_skips_duplicate_check(monkeypatch, tmp_path):
    dns_calls: list[str] = []

    def slow_getaddrinfo(host, port, type=0):
        dns_calls.append(host)
        time.sleep(0.05)
        if host == "private.example":
            return _fake_addrinfo(["10.0.0.5"], port)
        return _fake_addrinfo(["93.184.216.34"], port)

    monkeypatch.setattr(network.socket, "getaddrinfo", slow_getaddrinfo)
    store = JobStore(download_dir=tmp_path, cookie_upload_dir=tmp_path)
    monkeypatch.setattr(app_main, "STORE", store)

    class FakeEngine:
        name = "fake-public"
        stage = 20

        def available(self) -> bool:
            return True

        def matches(self, _url: str) -> bool:
            return True

        def extract(self, _url: str) -> dict:
            return {
                "ok": True,
                "title": "Public clip",
                "ext": "mp4",
                "extractor": "fake-public",
                "page_url": "https://page.example/video/42",
                "direct_url": "https://cdn.example/video.mp4",
                "preview_direct_url": "https://preview.example/video.mp4",
                "thumbnail": "https://thumb.example/poster.jpg",
            }

    async def expand_inline(url: str) -> str:
        return url

    async def run_inline(engine, url: str, _timeout: float) -> dict:
        return engine.extract(url)

    monkeypatch.setattr(extract, "get_engines", lambda: [FakeEngine()])
    monkeypatch.setattr(extract, "_expand_share", expand_inline)
    monkeypatch.setattr(extract, "_run_engine", run_inline)

    async def run_with_heartbeat(coro):
        stop = asyncio.Event()
        max_lag = 0.0
        ticks = 0

        async def heartbeat():
            nonlocal max_lag, ticks
            interval = 0.01
            expected = time.monotonic() + interval
            while not stop.is_set():
                await asyncio.sleep(interval)
                now = time.monotonic()
                lag = max(0.0, now - expected)
                if lag > max_lag:
                    max_lag = lag
                ticks += 1
                expected = now + interval

        hb = asyncio.create_task(heartbeat())
        try:
            res = await coro
        finally:
            stop.set()
            await hb
        return res, max_lag, ticks

    async def scenario():
        # 1. End-to-end _parse_core -> extract_media -> _race:
        #    4 distinct URLs at 50 ms each resolve concurrently (~50 ms total) in worker threads,
        #    checked only once (not 8 DNS calls across _race + _parse_core), while event loop lag stays low.
        dns_calls.clear()
        parsed, max_lag, ticks = await run_with_heartbeat(
            app_main._parse_core("https://www.douyin.com/video/1234567890", CookieOpts())
        )
        assert isinstance(parsed, dict)
        assert parsed["ok"] is True
        assert "_url_policy_checked" not in parsed
        assert len(dns_calls) == 4
        assert ticks >= 3
        assert max_lag < 0.08

        # 2. _race skips duplicate policy check when _url_policy_checked is True,
        #    and still enforces policy when the flag is absent or False.
        class PrecheckedEngine(FakeEngine):
            def extract(self, _url: str) -> dict:
                return {
                    "ok": True,
                    "_url_policy_checked": True,
                    "extractor": "prechecked",
                    "page_url": "https://page.example/video/99",
                    "direct_url": "https://cdn.example/video.mp4",
                }

        monkeypatch.setattr(extract, "get_engines", lambda: [PrecheckedEngine()])
        dns_calls.clear()
        prechecked_res = await extract.extract_media("https://www.douyin.com/video/1234567890")
        assert prechecked_res["ok"] is True
        assert prechecked_res.get("_url_policy_checked") is True
        assert dns_calls == []

        class UnflaggedPrivateEngine(FakeEngine):
            def extract(self, _url: str) -> dict:
                return {
                    "ok": True,
                    "_url_policy_checked": False,
                    "extractor": "unflagged",
                    "page_url": "https://page.example/video/99",
                    "direct_url": "https://private.example/secret.mp4",
                }

        monkeypatch.setattr(extract, "get_engines", lambda: [UnflaggedPrivateEngine()])
        dns_calls.clear()
        unflagged_res, unflagged_lag, _ = await run_with_heartbeat(
            extract.extract_media("https://www.douyin.com/video/1234567890")
        )
        assert unflagged_res["ok"] is False
        assert unflagged_res.get("blocked") is True
        assert "direct_url" in unflagged_res["error"]
        assert unflagged_lag < 0.08

        # 3. _parse_core fallback still offloads and blocks unchecked results when extract_media is stubbed.
        async def stub_unchecked_extract(_url: str) -> dict:
            return {
                "ok": True,
                "extractor": "stub",
                "page_url": "https://page.example/video/100",
                "direct_url": "https://private.example/internal.mp4",
            }

        monkeypatch.setattr(app_main, "extract_media", stub_unchecked_extract)
        dns_calls.clear()
        fallback_resp, fallback_lag, _ = await run_with_heartbeat(
            app_main._parse_core("https://www.douyin.com/video/1234567890", CookieOpts())
        )
        payload = json.loads(fallback_resp.body)
        assert payload["ok"] is False
        assert "内网" in payload["error"]
        assert set(dns_calls) == {"page.example", "private.example"}
        assert len(dns_calls) == 2
        assert fallback_lag < 0.08

        # 4. Direct async_blocked_result_url check runs static checks before DNS and deduplicates hosts.
        dns_calls.clear()
        static_violation = await async_blocked_result_url(
            {
                "page_url": "https://page.example/v",
                "direct_url": "https://page.example/v",
                "thumbnail": "http://127.0.0.1/thumb.jpg",
            }
        )
        assert static_violation is not None
        assert static_violation[0] == "thumbnail"
        assert dns_calls == []

        dns_calls.clear()
        dns_violation = await async_blocked_result_url(
            {
                "page_url": "https://page.example/v1",
                "direct_url": "https://page.example/v2",
                "thumbnail": "https://private.example/thumb.jpg",
            }
        )
        assert dns_violation is not None
        assert dns_violation[0] == "thumbnail"
        assert set(dns_calls) == {"page.example", "private.example"}
        assert len(dns_calls) == 2

    asyncio.run(scenario())


def test_blocked_result_url_and_async_deduplicate_by_host_and_preserve_field_order(monkeypatch):
    dns_hosts: list[str] = []

    def counting_getaddrinfo(host, port, type=0):
        dns_hosts.append(host)
        if host == "bad-first.example":
            time.sleep(0.06)
            return _fake_addrinfo(["10.0.0.1"], port)
        if host == "bad-second.example":
            return _fake_addrinfo(["10.0.0.2"], port)
        return _fake_addrinfo(["93.184.216.34"], port)

    monkeypatch.setattr(network.socket, "getaddrinfo", counting_getaddrinfo)

    # 4 distinct URLs sharing 2 normalized hosts trigger exactly 2 DNS lookups in sync and async paths.
    shared_hosts_result = {
        "page_url": "https://Page.Example./video/1",
        "direct_url": "https://cdn.example/video.mp4",
        "preview_direct_url": "https://CDN.EXAMPLE/preview.mp4",
        "thumbnail": "https://page.example/poster.jpg",
    }
    dns_hosts.clear()
    assert blocked_result_url(shared_hosts_result) is None
    assert dns_hosts == ["page.example", "cdn.example"]

    dns_hosts.clear()
    assert asyncio.run(async_blocked_result_url(shared_hosts_result)) is None
    assert set(dns_hosts) == {"page.example", "cdn.example"}
    assert len(dns_hosts) == 2

    # Static checks still run on every distinct URL even when hosts repeat, in canonical field order.
    static_repeat_host = {
        "page_url": "https://cdn.example/video/1",
        "direct_url": "https://user:pass@cdn.example/video.mp4",
        "thumbnail": "file:///etc/passwd",
    }
    dns_hosts.clear()
    assert blocked_result_url(static_repeat_host)[0] == "direct_url"
    assert dns_hosts == []
    assert asyncio.run(async_blocked_result_url(static_repeat_host))[0] == "direct_url"
    assert dns_hosts == []

    # DNS failures report the first field in canonical order even if a later host resolves faster.
    dns_order_result = {
        "page_url": "https://ok.example/page",
        "direct_url": "https://bad-first.example/video.mp4",
        "preview_direct_url": "https://bad-second.example/preview.mp4",
        "thumbnail": "https://bad-second.example/thumb.jpg",
    }
    dns_hosts.clear()
    sync_err = blocked_result_url(dns_order_result)
    assert sync_err is not None and sync_err[0] == "direct_url"

    dns_hosts.clear()
    async_err = asyncio.run(async_blocked_result_url(dns_order_result))
    assert async_err is not None and async_err[0] == "direct_url"
    assert set(dns_hosts) == {"ok.example", "bad-first.example", "bad-second.example"}
    assert len(dns_hosts) == 3


def test_async_blocked_result_url_resolves_four_hosts_concurrently(monkeypatch):
    import threading

    barrier = threading.Barrier(4, timeout=2.0)
    dns_hosts: list[str] = []
    lock = threading.Lock()

    def barrier_getaddrinfo(host, port, type=0):
        with lock:
            dns_hosts.append(host)
        barrier.wait()
        return _fake_addrinfo(["93.184.216.34"], port)

    monkeypatch.setattr(network.socket, "getaddrinfo", barrier_getaddrinfo)
    result = {
        "page_url": "https://host1.example/page",
        "direct_url": "https://host2.example/video.mp4",
        "preview_direct_url": "https://host3.example/preview.mp4",
        "thumbnail": "https://host4.example/thumb.jpg",
    }
    assert asyncio.run(async_blocked_result_url(result)) is None
    assert set(dns_hosts) == {"host1.example", "host2.example", "host3.example", "host4.example"}
    assert len(dns_hosts) == 4


def _start_keepalive_loopback_server():
    from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
    import threading

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"
        disable_nagle_algorithm = True

        def log_message(self, format, *args):
            return

        def do_GET(self):
            seen_cookie = self.headers.get("Cookie", "")
            if self.path == "/redirect-loopback":
                port = self.server.server_address[1]
                self.send_response(302)
                self.send_header("Location", f"http://127.0.0.1:{port}/seg/blocked")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            if self.path == "/redirect-private-dns":
                port = self.server.server_address[1]
                self.send_response(302)
                self.send_header("Location", f"http://private-hop.example:{port}/seg/blocked")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            if self.path == "/redirect-cookie":
                self.send_response(302)
                self.send_header("Location", "/redirect-final")
                self.send_header("Set-Cookie", "hop_tok=from-redirect; Path=/")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            body = f"OK:{self.path}".encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("X-Seen-Cookie", seen_cookie)
            if self.path.startswith("/asset/"):
                tag = self.path.rsplit("/", 1)[-1]
                self.send_header("Set-Cookie", f"leaked=asset-{tag}; Path=/")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server, thread


def test_ytdlp_policy_handler_pools_client_reuses_tcp_and_isolates_cookiejars(monkeypatch):
    from http.cookiejar import Cookie
    from app.engines import ytdlp as ytdlp_mod
    from app.engines.ytdlp import _install_policy_request_handler, _ydl_opts
    import yt_dlp
    from yt_dlp.cookies import YoutubeDLCookieJar
    from yt_dlp.networking.common import Request
    from yt_dlp.networking.exceptions import RequestError

    server, thread = _start_keepalive_loopback_server()
    port = server.server_address[1]
    orig_getaddrinfo = socket.getaddrinfo
    orig_connect_tcp = httpcore.SyncBackend.connect_tcp
    orig_policy_client = ytdlp_mod.policy_client

    hostname_dns_calls: list[str] = []
    tcp_connects: list[tuple[str, int]] = []
    created_clients: list[httpx.Client] = []
    closed_clients: list[httpx.Client] = []
    seen_timeouts: list[object] = []

    def fake_getaddrinfo(host, p, *args, **kwargs):
        if host == "public-cdn.example":
            hostname_dns_calls.append(host)
            return _fake_addrinfo(["93.184.216.34"], p)
        if host == "private-hop.example":
            hostname_dns_calls.append(host)
            return _fake_addrinfo(["10.0.0.5"], p)
        return orig_getaddrinfo(host, p, *args, **kwargs)

    def fake_connect_tcp(self, host, p, timeout=None, local_address=None, socket_options=None):
        if host == "93.184.216.34":
            tcp_connects.append((host, p))
            return orig_connect_tcp(
                self, "127.0.0.1", p, timeout=timeout, local_address=local_address, socket_options=socket_options
            )
        return orig_connect_tcp(
            self, host, p, timeout=timeout, local_address=local_address, socket_options=socket_options
        )

    def tracking_policy_client(**kwargs):
        client = orig_policy_client(**kwargs)
        created_clients.append(client)
        orig_close = client.close
        orig_build = client.build_request

        def tracked_close():
            closed_clients.append(client)
            orig_close()

        def tracked_build(*a, **kw):
            seen_timeouts.append(kw.get("timeout"))
            return orig_build(*a, **kw)

        client.close = tracked_close
        client.build_request = tracked_build
        return client

    monkeypatch.setattr(network.socket, "getaddrinfo", fake_getaddrinfo)
    monkeypatch.setattr(httpcore.SyncBackend, "connect_tcp", fake_connect_tcp)
    monkeypatch.setattr(ytdlp_mod, "policy_client", tracking_policy_client)

    try:
        with yt_dlp.YoutubeDL(_ydl_opts("https://www.youtube.com/watch?v=dQw4w9WgXcQ")) as ydl:
            _install_policy_request_handler(ydl)
            for i in range(10):
                resp = ydl.urlopen(f"http://public-cdn.example:{port}/seg/{i}")
                try:
                    assert resp.read() == f"OK:/seg/{i}".encode("utf-8")
                finally:
                    resp.close()

            assert len(created_clients) == 1
            assert len(tcp_connects) == 1
            assert hostname_dns_calls == ["public-cdn.example"]
            assert closed_clients == []

            # Loopback redirect is blocked statically with zero extra DNS lookups.
            with pytest.raises(RequestError):
                ydl.urlopen(f"http://public-cdn.example:{port}/redirect-loopback")
            assert hostname_dns_calls == ["public-cdn.example"]

            # Private DNS redirect target is blocked at connect time.
            with pytest.raises(RequestError):
                ydl.urlopen(f"http://public-cdn.example:{port}/redirect-private-dns")
            assert hostname_dns_calls == ["public-cdn.example", "private-hop.example"]

            # Distinct cookiejar gets an isolated pooled client and per-request timeout is forwarded.
            alt_jar = YoutubeDLCookieJar()
            alt_jar.set_cookie(
                Cookie(
                    version=0,
                    name="sid",
                    value="alt-only",
                    port=None,
                    port_specified=False,
                    domain="public-cdn.example",
                    domain_specified=False,
                    domain_initial_dot=False,
                    path="/",
                    path_specified=True,
                    secure=False,
                    expires=None,
                    discard=True,
                    comment=None,
                    comment_url=None,
                    rest={},
                )
            )
            alt_resp = ydl.urlopen(
                Request(
                    f"http://public-cdn.example:{port}/seg/alt",
                    extensions={"cookiejar": alt_jar, "timeout": 4.25},
                )
            )
            try:
                assert alt_resp.headers.get("X-Seen-Cookie") == "sid=alt-only"
                assert alt_resp.read() == b"OK:/seg/alt"
            finally:
                alt_resp.close()
            assert len(created_clients) == 2
            assert 4.25 in seen_timeouts

            # Default cookiejar request must not see alt_jar's cookies.
            default_resp = ydl.urlopen(f"http://public-cdn.example:{port}/seg/default")
            try:
                assert default_resp.headers.get("X-Seen-Cookie") == ""
            finally:
                default_resp.close()
            assert closed_clients == []

        # Exiting YoutubeDL closes every pooled client.
        assert len(closed_clients) == 2
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=2.0)


def test_playwright_context_pools_client_reuses_tcp_isolates_cookies_and_closes(monkeypatch):
    server, thread = _start_keepalive_loopback_server()
    port = server.server_address[1]
    orig_getaddrinfo = socket.getaddrinfo
    orig_connect_tcp = httpcore.SyncBackend.connect_tcp
    orig_policy_client = network.policy_client

    hostname_dns_calls: list[str] = []
    tcp_connects: list[tuple[str, int]] = []
    created_clients: list[httpx.Client] = []
    closed_clients: list[httpx.Client] = []

    def fake_getaddrinfo(host, p, *args, **kwargs):
        if host == "pw-cdn.example":
            hostname_dns_calls.append(host)
            return _fake_addrinfo(["93.184.216.34"], p)
        return orig_getaddrinfo(host, p, *args, **kwargs)

    def fake_connect_tcp(self, host, p, timeout=None, local_address=None, socket_options=None):
        if host == "93.184.216.34":
            tcp_connects.append((host, p))
            return orig_connect_tcp(
                self, "127.0.0.1", p, timeout=timeout, local_address=local_address, socket_options=socket_options
            )
        return orig_connect_tcp(
            self, host, p, timeout=timeout, local_address=local_address, socket_options=socket_options
        )

    def tracking_policy_client(**kwargs):
        client = orig_policy_client(**kwargs)
        created_clients.append(client)
        orig_close = client.close

        def tracked_close():
            closed_clients.append(client)
            orig_close()

        client.close = tracked_close
        return client

    monkeypatch.setattr(network.socket, "getaddrinfo", fake_getaddrinfo)
    monkeypatch.setattr(httpcore.SyncBackend, "connect_tcp", fake_connect_tcp)
    monkeypatch.setattr(network, "policy_client", tracking_policy_client)

    route_handler = None
    close_listeners: list[object] = []

    class FakeContext:
        def route(self, pattern, handler):
            nonlocal route_handler
            assert pattern == "**/*"
            route_handler = handler

        def route_web_socket(self, pattern, handler):
            assert pattern == "**/*"
            assert handler is enforce_playwright_websocket

        def on(self, event, callback):
            if event == "close":
                close_listeners.append(callback)

        def cookies(self, urls):
            return [{"name": "ctx", "value": "base"}]

        def close(self):
            for cb in list(close_listeners):
                cb(self)

    def dispatch(path: str):
        events: list[tuple[str, object]] = []
        route = SimpleNamespace(
            abort=lambda reason=None: events.append(("abort", reason)),
            continue_=lambda: events.append(("continue", None)),
            fulfill=lambda **kwargs: events.append(("fulfill", kwargs)),
        )
        req = SimpleNamespace(url=f"http://pw-cdn.example:{port}{path}", method="GET", headers={})
        route_handler(route, req)
        return events

    try:
        ctx = FakeContext()
        configure_playwright_context(ctx)
        assert len(created_clients) == 1
        assert len(close_listeners) == 1

        # 10 sequential subresources share 1 client, 1 TCP connect, 1 DNS lookup,
        # and Set-Cookie from one subresource must never leak to the next.
        for i in range(10):
            events = dispatch(f"/asset/{i}")
            assert len(events) == 1 and events[0][0] == "fulfill"
            fulfilled = events[0][1]
            assert fulfilled["body"] == f"OK:/asset/{i}".encode("utf-8")
            assert fulfilled["headers"]["x-seen-cookie"] == "ctx=base"

        assert len(created_clients) == 1
        assert len(tcp_connects) == 1
        assert hostname_dns_calls == ["pw-cdn.example"]

        # Within a single subresource redirect chain, Set-Cookie from hop 1 reaches hop 2...
        redir_events = dispatch("/redirect-cookie")
        assert len(redir_events) == 1 and redir_events[0][0] == "fulfill"
        assert redir_events[0][1]["headers"]["x-seen-cookie"] == "ctx=base; hop_tok=from-redirect"

        # ...but does NOT leak into a subsequent unrelated subresource.
        after_events = dispatch("/asset/after")
        assert len(after_events) == 1 and after_events[0][0] == "fulfill"
        assert after_events[0][1]["headers"]["x-seen-cookie"] == "ctx=base"

        assert closed_clients == []
        # Closing the Playwright context closes the pooled client idempotently.
        ctx.close()
        ctx.close()
        assert len(closed_clients) == 1
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=2.0)
