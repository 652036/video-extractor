"""Controlled local/fixture unit tests for outbound URL policy and SSRF protections."""

from __future__ import annotations

import asyncio
from http.server import BaseHTTPRequestHandler, HTTPServer
import socket
import sys
import threading
from types import SimpleNamespace

from fastapi.testclient import TestClient
import httpcore
import httpx
import pytest

from app import media_validation, network, preview
from app.cookies import CookieOpts, cookie_scope
from app.engines import douyin_browser, sharepage
from app.jobs import JobStore
from app.main import app as fastapi_app
from app.network import (
    BlockedUrlError,
    _PinnedAsyncBackend,
    _PinnedSyncBackend,
    blocked_result_url,
    enforce_playwright_route,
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
            return

    server = HTTPServer(("127.0.0.1", 0), Handler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield SimpleNamespace(port=port, hits=hits, url=f"http://127.0.0.1:{port}/canary-marker")
    finally:
        server.shutdown()
        server.server_close()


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
def test_ensure_allowed_url_rejects_non_public_and_non_http_urls(url):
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
    calls = {"count": 0}

    def rebinding_getaddrinfo(host, port, type=0):
        calls["count"] += 1
        # First call (request hook) returns public IP; connect-time call rebinds to loopback.
        ip = "93.184.216.34" if calls["count"] == 1 else "127.0.0.1"
        return _fake_addrinfo([ip], port)

    monkeypatch.setattr(network.socket, "getaddrinfo", rebinding_getaddrinfo)
    with policy_client(follow_redirects=True) as client:
        with pytest.raises(BlockedUrlError):
            client.get("http://rebind.example/video.mp4")
    assert calls["count"] == 2

    # Verify connect_tcp connects directly to the validated IP, not the hostname.
    connected_hosts: list[str] = []
    monkeypatch.setattr(
        network.socket,
        "getaddrinfo",
        lambda host, port, type=0: _fake_addrinfo(["93.184.216.34"], port),
    )

    def fake_super_connect(self, host, port, timeout=None, local_address=None, socket_options=None):
        connected_hosts.append(host)
        return SimpleNamespace()

    monkeypatch.setattr(httpcore.SyncBackend, "connect_tcp", fake_super_connect)
    backend = _PinnedSyncBackend()
    backend.connect_tcp("cdn.example", 443)
    assert connected_hosts == ["93.184.216.34"]

    with pytest.raises(BlockedUrlError):
        backend.connect_unix_socket("/tmp/test.sock")


def test_pinned_async_backend_blocks_dns_rebinding_and_pins_validated_ip(monkeypatch):
    async def scenario():
        calls = {"count": 0}

        def rebinding_getaddrinfo(host, port, type=0):
            calls["count"] += 1
            ip = "93.184.216.34" if calls["count"] == 1 else "127.0.0.1"
            return _fake_addrinfo([ip], port)

        monkeypatch.setattr(network.socket, "getaddrinfo", rebinding_getaddrinfo)
        async with policy_async_client(follow_redirects=True) as client:
            with pytest.raises(BlockedUrlError):
                await client.get("http://rebind.example/video.mp4")
        assert calls["count"] == 2

        connected_hosts: list[str] = []
        monkeypatch.setattr(
            network.socket,
            "getaddrinfo",
            lambda host, port, type=0: _fake_addrinfo(["93.184.216.34"], port),
        )
        backend = _PinnedAsyncBackend()

        async def fake_inner_connect(host, port, timeout=None, local_address=None, socket_options=None):
            connected_hosts.append(host)
            return SimpleNamespace()

        monkeypatch.setattr(backend._inner, "connect_tcp", fake_inner_connect)
        await backend.connect_tcp("cdn.example", 443)
        assert connected_hosts == ["93.184.216.34"]

        with pytest.raises(BlockedUrlError):
            await backend.connect_unix_socket("/tmp/test.sock")

    asyncio.run(scenario())


def test_preview_blocks_loopback_redirect_and_never_hits_canary(monkeypatch, tmp_path, canary_server):
    store = JobStore(download_dir=tmp_path, cookie_upload_dir=tmp_path)
    limiter = CapacityLimiter(4)
    monkeypatch.setattr(preview, "STORE", store)
    monkeypatch.setattr(preview, "PREVIEW_ADMISSION", limiter)
    monkeypatch.setattr(preview, "PREVIEW_RATE", SlidingWindowRateLimiter(1000))
    monkeypatch.setattr(preview, "_ACTIVE_PREVIEWS", set())

    def redirect_to_canary(req: httpx.Request) -> httpx.Response:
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


def test_media_validation_probe_raises_blocked_url_error_on_loopback_redirect(monkeypatch, canary_server):
    def redirect_to_canary(req: httpx.Request) -> httpx.Response:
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

    monkeypatch.setitem(sys.modules, "curl_cffi", SimpleNamespace(requests=SimpleNamespace(get=None)))
    monkeypatch.setitem(sys.modules, "curl_cffi.const", SimpleNamespace(CurlOpt=FakeCurlOpt))

    def fail_httpx(request):
        raise httpx.ConnectError("force curl fallback", request=request)

    def fake_curl_get(url, **kwargs):
        curl_calls.append((url, kwargs))
        return SimpleNamespace(status_code=302, headers={"location": canary_server.url}, url=url, text="")

    sys.modules["curl_cffi"].requests.get = fake_curl_get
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


def test_douyin_browser_verify_blocks_direct_and_redirect_and_enforces_max_redirects(monkeypatch, canary_server):
    page_calls: list[tuple[str, dict]] = []

    class FakeRequest:
        def __init__(self, responder):
            self._responder = responder

        def get(self, url, **kwargs):
            page_calls.append((url, kwargs))
            return self._responder(url, kwargs)

    fake_page = SimpleNamespace(
        request=FakeRequest(
            lambda url, kwargs: SimpleNamespace(status=200, headers={"content-type": "video/mp4"}, body=lambda: MP4)
        )
    )

    # Direct blocked URLs (WeChat Channels hint + loopback + private + file) must never call page.request.get.
    for blocked in (
        f"http://127.0.0.1:{canary_server.port}/weixin.qq.com/tv/aweme/v1/play/canary.mp4",
        canary_server.url,
        "http://10.0.0.1/video.mp4",
        "https://www.netflix.com/title/1",
        "file:///canary",
    ):
        assert douyin_browser._verify(blocked, fake_page) is False
    assert page_calls == []
    assert canary_server.hits == []

    # Blocked redirect in _verify_httpx must raise BlockedUrlError and NOT fall back to _verify_page.
    monkeypatch.setattr(
        douyin_browser,
        "policy_client",
        lambda **kwargs: policy_client(
            transport=httpx.MockTransport(
                lambda req: httpx.Response(302, headers={"Location": canary_server.url})
            ),
            **kwargs,
        ),
    )
    with pytest.raises(BlockedUrlError):
        douyin_browser._verify_httpx("https://media.test/redirect")
    assert douyin_browser._verify("https://media.test/redirect", fake_page) is False
    assert page_calls == []
    assert canary_server.hits == []

    # Non-policy failure in _verify_httpx falls back to _verify_page with max_redirects=0.
    monkeypatch.setattr(
        douyin_browser,
        "policy_client",
        lambda **kwargs: policy_client(
            transport=httpx.MockTransport(lambda req: httpx.Response(403, content=b"waf")),
            **kwargs,
        ),
    )

    # _verify_page follows allowed relative redirect then stops before blocked redirect hop.
    def page_redirect_to_blocked(url, kwargs):
        assert kwargs["max_redirects"] == 0
        if url == "https://media.test/start":
            return SimpleNamespace(status=302, headers={"location": "/hop2"}, url=url, body=lambda: b"")
        if url == "https://media.test/hop2":
            return SimpleNamespace(status=302, headers={"location": canary_server.url}, url=url, body=lambda: b"")
        raise AssertionError(f"unexpected url: {url}")

    page_calls.clear()
    blocked_page = SimpleNamespace(request=FakeRequest(page_redirect_to_blocked))
    assert douyin_browser._verify("https://media.test/start", blocked_page) is False
    assert [u for u, _ in page_calls] == ["https://media.test/start", "https://media.test/hop2"]
    assert all(kw["max_redirects"] == 0 for _, kw in page_calls)
    assert canary_server.hits == []

    # _verify_page succeeds on allowed redirect chain returning valid MP4.
    def page_redirect_to_mp4(url, kwargs):
        assert kwargs["max_redirects"] == 0
        if url == "https://media.test/start":
            return SimpleNamespace(status=302, headers={"location": "/final.mp4"}, url=url, body=lambda: b"")
        if url == "https://media.test/final.mp4":
            return SimpleNamespace(status=206, headers={"content-type": "video/mp4"}, url=url, body=lambda: MP4)
        raise AssertionError(f"unexpected url: {url}")

    page_calls.clear()
    ok_page = SimpleNamespace(request=FakeRequest(page_redirect_to_mp4))
    assert douyin_browser._verify("https://media.test/start", ok_page) is True
    assert [u for u, _ in page_calls] == ["https://media.test/start", "https://media.test/final.mp4"]


def test_enforce_playwright_route_aborts_blocked_and_continues_allowed():
    events: list[tuple[str, str | None]] = []

    class FakeRoute:
        def abort(self, reason=None):
            events.append(("abort", reason))

        def continue_(self):
            events.append(("continue", None))

    enforce_playwright_route(FakeRoute(), SimpleNamespace(url="http://127.0.0.1:8000/canary"))
    enforce_playwright_route(FakeRoute(), SimpleNamespace(url="http://169.254.169.254/latest/meta-data/"))
    enforce_playwright_route(FakeRoute(), SimpleNamespace(url="file:///canary"))
    enforce_playwright_route(FakeRoute(), SimpleNamespace(url="https://93.184.216.34/video.mp4"))

    assert events == [
        ("abort", "blockedbyclient"),
        ("abort", "blockedbyclient"),
        ("abort", "blockedbyclient"),
        ("continue", None),
    ]
