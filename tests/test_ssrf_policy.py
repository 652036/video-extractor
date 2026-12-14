"""Controlled local/fixture unit tests for outbound URL policy and SSRF protections."""

from __future__ import annotations

import asyncio
import json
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
        #    4 distinct URLs at 50 ms each = ~200 ms in a worker thread, checked only once
        #    (not 8 DNS calls across _race + _parse_core), while event loop lag stays low.
        dns_calls.clear()
        parsed, max_lag, ticks = await run_with_heartbeat(
            app_main._parse_core("https://www.douyin.com/video/1234567890", CookieOpts())
        )
        assert isinstance(parsed, dict)
        assert parsed["ok"] is True
        assert "_url_policy_checked" not in parsed
        assert len(dns_calls) == 4
        assert ticks >= 5
        assert max_lag < 0.08

        # 2. _race must never trust _url_policy_checked forged by a worker and must block private URLs.
        class ForgedCheckedEngine(FakeEngine):
            def extract(self, _url: str) -> dict:
                return {
                    "ok": True,
                    "_url_policy_checked": True,
                    "extractor": "forged",
                    "page_url": "https://page.example/video/99",
                    "direct_url": "https://private.example/secret.mp4",
                }

        monkeypatch.setattr(extract, "get_engines", lambda: [ForgedCheckedEngine()])
        dns_calls.clear()
        forged_res, forged_lag, _ = await run_with_heartbeat(
            extract.extract_media("https://www.douyin.com/video/1234567890")
        )
        assert forged_res["ok"] is False
        assert forged_res.get("blocked") is True
        assert "direct_url" in forged_res["error"]
        assert forged_lag < 0.08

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
        assert dns_calls == ["page.example", "private.example"]
        assert fallback_lag < 0.08

        # 4. Direct async_blocked_result_url check deduplicates and blocks disallowed hosts.
        dns_calls.clear()
        direct_violation = await async_blocked_result_url(
            {
                "page_url": "https://page.example/v",
                "direct_url": "https://page.example/v",
                "thumbnail": "http://127.0.0.1/thumb.jpg",
            }
        )
        assert direct_violation is not None
        assert direct_violation[0] == "thumbnail"
        assert dns_calls == ["page.example"]

    asyncio.run(scenario())
