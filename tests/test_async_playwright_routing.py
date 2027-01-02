"""Unit and local loopback regression tests for async Playwright routing and asset filtering."""

from __future__ import annotations

import asyncio
import gzip
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import socket
import threading
import time
from types import SimpleNamespace

import httpx
import pytest

from app import network
from app.engines import douyin_browser, xianyu
from app.network import (
    _PW_DEFAULT_BLOCKED_RESOURCE_TYPES,
    _PW_MAX_REDIRECTS,
    _PW_RESOURCE_MAX_BYTES,
    configure_playwright_context_async,
    enforce_playwright_route_async,
    enforce_playwright_websocket_async,
    policy_async_client,
)

MP4 = b"\x00\x00\x00\x18ftypisom\x00\x00\x02\x00isomiso2mp41" + b"\x00" * 64


def _fake_addrinfo(ips: list[str], port: int):
    return [
        (socket.AF_INET6 if ":" in ip else socket.AF_INET, socket.SOCK_STREAM, 6, "", (ip, port))
        for ip in ips
    ]


class _FakeAsyncRoute:
    def __init__(self) -> None:
        self.events: list[tuple[str, object]] = []

    async def abort(self, reason: str | None = None) -> None:
        self.events.append(("abort", reason))

    async def continue_(self) -> None:
        self.events.append(("continue", None))

    async def fulfill(self, **kwargs) -> None:
        self.events.append(("fulfill", kwargs))


@pytest.mark.parametrize("resource_type", sorted(_PW_DEFAULT_BLOCKED_RESOURCE_TYPES))
def test_async_route_aborts_non_essential_assets_without_http_or_cookie_lookups(
    monkeypatch, resource_type: str
):
    http_calls: list[str] = []
    cookie_lookups: list[str] = []

    async def handler(req: httpx.Request) -> httpx.Response:
        http_calls.append(str(req.url))
        return httpx.Response(200, content=b"should-not-fetch")

    monkeypatch.setattr(
        network,
        "policy_async_client",
        lambda **kwargs: policy_async_client(transport=httpx.MockTransport(handler), **kwargs),
    )

    class FakeContext:
        async def cookies(self, urls):
            cookie_lookups.extend(urls)
            return [{"name": "sid", "value": "secret"}]

    route = _FakeAsyncRoute()
    req = SimpleNamespace(
        url="https://93.184.216.34/assets/banner.png",
        method="GET",
        resource_type=resource_type,
        headers={},
    )
    asyncio.run(enforce_playwright_route_async(route, req, context=FakeContext()))

    assert route.events == [("abort", "blockedbyclient")]
    assert http_calls == []
    assert cookie_lookups == []


@pytest.mark.parametrize("resource_type", ["document", "script", "xhr", "fetch", "media"])
def test_async_route_allows_essential_resource_types_and_preserves_media_headers(
    monkeypatch, resource_type: str
):
    async def handler(req: httpx.Request) -> httpx.Response:
        ct = "video/mp4" if resource_type == "media" else "application/json"
        return httpx.Response(200, headers={"Content-Type": ct}, content=MP4)

    monkeypatch.setattr(
        network,
        "policy_async_client",
        lambda **kwargs: policy_async_client(transport=httpx.MockTransport(handler), **kwargs),
    )

    route = _FakeAsyncRoute()
    req = SimpleNamespace(
        url="https://93.184.216.34/resource",
        method="GET",
        resource_type=resource_type,
        headers={},
    )
    asyncio.run(enforce_playwright_route_async(route, req))

    assert len(route.events) == 1
    kind, fulfilled = route.events[0]
    assert kind == "fulfill"
    assert fulfilled["status"] == 200
    assert fulfilled["body"] == MP4
    if resource_type == "media":
        assert fulfilled["headers"]["content-type"] == "video/mp4"


def test_async_route_configurable_blocked_resource_types(monkeypatch):
    async def handler(req: httpx.Request) -> httpx.Response:
        return httpx.Response(200, content=b"img-bytes")

    monkeypatch.setattr(
        network,
        "policy_async_client",
        lambda **kwargs: policy_async_client(transport=httpx.MockTransport(handler), **kwargs),
    )

    # Passing an empty blocked set allows image requests through.
    route_allowed = _FakeAsyncRoute()
    req = SimpleNamespace(url="https://93.184.216.34/a.png", method="GET", resource_type="image", headers={})
    asyncio.run(enforce_playwright_route_async(route_allowed, req, blocked_resource_types=()))
    assert route_allowed.events[0][0] == "fulfill"
    assert route_allowed.events[0][1]["body"] == b"img-bytes"

    # Passing a custom blocked set aborts matching types.
    route_blocked = _FakeAsyncRoute()
    req_other = SimpleNamespace(url="https://93.184.216.34/a.bin", method="GET", resource_type="other", headers={})
    asyncio.run(enforce_playwright_route_async(route_blocked, req_other, blocked_resource_types={"other"}))
    assert route_blocked.events == [("abort", "blockedbyclient")]


@pytest.mark.parametrize("tail, expected", [(b"34", b"1234"), (b"345", None)])
def test_async_route_bounds_stream_and_closes_upstream_on_first_exceeding_chunk(
    monkeypatch, tail: bytes, expected: bytes | None
):
    closed: list[bool] = []

    class Chunks(httpx.AsyncByteStream):
        async def __aiter__(self):
            yield b"12"
            yield tail
            if expected is None:
                pytest.fail("should stop at the first over-budget chunk")

        async def aclose(self):
            closed.append(True)

    async def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, stream=Chunks())

    monkeypatch.setattr(network, "_PW_MAX_RESPONSE_BYTES", 4)
    monkeypatch.setattr(
        network,
        "policy_async_client",
        lambda **kwargs: policy_async_client(transport=httpx.MockTransport(handler), **kwargs),
    )

    route = _FakeAsyncRoute()
    req = SimpleNamespace(url="https://93.184.216.34/sample", resource_type="xhr", headers={})
    asyncio.run(enforce_playwright_route_async(route, req))

    assert route.events == ([("abort", "failed")] if expected is None else [("fulfill", {
        "status": 200,
        "headers": {},
        "body": expected,
    })])
    assert closed == [True]


def test_async_route_enforces_tighter_media_cap_than_script_cap(monkeypatch):
    assert _PW_RESOURCE_MAX_BYTES["media"] < _PW_RESOURCE_MAX_BYTES["script"]

    media_cap = _PW_RESOURCE_MAX_BYTES["media"]
    closed_streams: list[str] = []

    class SizedStream(httpx.AsyncByteStream):
        def __init__(self, label: str, chunk_size: int, count: int) -> None:
            self.label = label
            self.chunk_size = chunk_size
            self.count = count

        async def __aiter__(self):
            for _ in range(self.count):
                yield b"x" * self.chunk_size

        async def aclose(self):
            closed_streams.append(self.label)

    async def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/big-media":
            return httpx.Response(200, headers={"Content-Type": "video/mp4"}, stream=SizedStream("media", media_cap + 1, 2))
        return httpx.Response(200, headers={"Content-Type": "application/javascript"}, stream=SizedStream("script", media_cap + 1, 1))

    monkeypatch.setattr(
        network,
        "policy_async_client",
        lambda **kwargs: policy_async_client(transport=httpx.MockTransport(handler), **kwargs),
    )

    media_route = _FakeAsyncRoute()
    asyncio.run(
        enforce_playwright_route_async(
            media_route,
            SimpleNamespace(url="https://93.184.216.34/big-media", resource_type="media", headers={}),
        )
    )
    assert media_route.events == [("abort", "failed")]

    script_route = _FakeAsyncRoute()
    asyncio.run(
        enforce_playwright_route_async(
            script_route,
            SimpleNamespace(url="https://93.184.216.34/app.js", resource_type="script", headers={}),
        )
    )
    assert script_route.events[0][0] == "fulfill"
    assert len(script_route.events[0][1]["body"]) == media_cap + 1
    assert closed_streams == ["media", "script"]


def test_async_route_aborts_blocked_ssrf_and_fulfills_allowed_via_pinned_client(monkeypatch):
    seen_headers: list[dict[str, str]] = []

    async def handler(req: httpx.Request) -> httpx.Response:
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
        "policy_async_client",
        lambda **kwargs: policy_async_client(transport=httpx.MockTransport(handler), **kwargs),
    )

    async def run():
        r1, r2, r3, r4 = _FakeAsyncRoute(), _FakeAsyncRoute(), _FakeAsyncRoute(), _FakeAsyncRoute()
        await enforce_playwright_route_async(r1, SimpleNamespace(url="http://127.0.0.1:8000/canary", resource_type="document"))
        await enforce_playwright_route_async(r2, SimpleNamespace(url="http://169.254.169.254/latest/meta-data/", resource_type="xhr"))
        await enforce_playwright_route_async(r3, SimpleNamespace(url="file:///canary", resource_type="document"))

        async def all_headers():
            return {"Referer": "https://www.douyin.com/", "Cookie": "token=abc", "Host": "evil.override"}

        await enforce_playwright_route_async(
            r4,
            SimpleNamespace(
                url="https://93.184.216.34/video.mp4",
                method="GET",
                resource_type="media",
                all_headers=all_headers,
                headers={},
            ),
        )
        return r1, r2, r3, r4

    r1, r2, r3, r4 = asyncio.run(run())
    assert r1.events == [("abort", "blockedbyclient")]
    assert r2.events == [("abort", "blockedbyclient")]
    assert r3.events == [("abort", "blockedbyclient")]
    assert len(r4.events) == 1 and r4.events[0][0] == "fulfill"
    fulfilled = r4.events[0][1]
    assert fulfilled["status"] == 200
    assert fulfilled["body"] == MP4
    assert fulfilled["headers"]["content-type"] == "video/mp4"
    assert fulfilled["headers"]["set-cookie"] == "sid=1; Path=/\npref=hd; Path=/"
    assert "content-encoding" not in fulfilled["headers"]
    assert seen_headers[0]["referer"] == "https://www.douyin.com/"
    assert seen_headers[0]["cookie"] == "token=abc"
    assert seen_headers[0]["host"] == "93.184.216.34"


@pytest.mark.usefixtures("mock_public_dns")
def test_async_route_blocks_loopback_redirect_enforces_max_redirects_and_scopes_cookies(
    monkeypatch,
):
    canary_url = "http://127.0.0.1:18080/canary"
    canary_hits: list[str] = []
    seen_requests: list[tuple[str, str | None]] = []
    cookie_lookups: list[str] = []

    async def handler(req: httpx.Request) -> httpx.Response:
        seen_requests.append((str(req.url), req.headers.get("cookie")))
        if str(req.url) == canary_url:
            canary_hits.append(req.url.path)
            return httpx.Response(200, content=b"CANARY_OK")
        if req.url.path == "/redirect-to-canary":
            return httpx.Response(302, headers={"Location": canary_url})
        if req.url.path == "/redirect-public":
            return httpx.Response(302, headers={"Location": "https://other.example/final"})
        if req.url.path.startswith("/loop/"):
            hop = int(req.url.path.rsplit("/", 1)[1])
            return httpx.Response(302, headers={"Location": f"https://start.example/loop/{hop + 1}"})
        return httpx.Response(200, headers={"Content-Type": "text/plain"}, content=b"ok")

    monkeypatch.setattr(
        network,
        "policy_async_client",
        lambda **kwargs: policy_async_client(transport=httpx.MockTransport(handler), **kwargs),
    )

    class FakeContext:
        async def cookies(self, urls):
            cookie_lookups.extend(urls)
            if any("start.example" in u for u in urls):
                return [{"name": "session", "value": "start-only"}]
            return []

    ctx = FakeContext()

    async def run():
        r_canary = _FakeAsyncRoute()
        await enforce_playwright_route_async(
            r_canary,
            SimpleNamespace(url="https://start.example/redirect-to-canary", method="GET", resource_type="xhr", headers={}),
            context=ctx,
        )
        assert r_canary.events == [("abort", "blockedbyclient")]
        assert canary_hits == []
        assert canary_url not in cookie_lookups

        seen_requests.clear()
        r_pub = _FakeAsyncRoute()
        await enforce_playwright_route_async(
            r_pub,
            SimpleNamespace(url="https://start.example/redirect-public", method="GET", resource_type="xhr", headers={}),
            context=ctx,
        )
        assert [k for k, _ in r_pub.events] == ["fulfill"]
        assert seen_requests == [
            ("https://start.example/redirect-public", "session=start-only"),
            ("https://other.example/final", None),
        ]

        seen_requests.clear()
        r_loop = _FakeAsyncRoute()
        await enforce_playwright_route_async(
            r_loop,
            SimpleNamespace(url="https://start.example/loop/0", method="GET", resource_type="document", headers={}),
            context=ctx,
        )
        assert r_loop.events == [("abort", "failed")]
        assert len(seen_requests) == _PW_MAX_REDIRECTS + 1

    asyncio.run(run())


def test_async_route_blocks_dns_rebinding_without_continue(monkeypatch):
    calls = {"count": 0}

    def loopback_getaddrinfo(host, port, type=0):
        calls["count"] += 1
        return _fake_addrinfo(["127.0.0.1"], port)

    monkeypatch.setattr(network.socket, "getaddrinfo", loopback_getaddrinfo)

    route = _FakeAsyncRoute()
    asyncio.run(
        enforce_playwright_route_async(
            route,
            SimpleNamespace(url="http://rebind.example/video.mp4", resource_type="media"),
        )
    )
    assert route.events == [("abort", "blockedbyclient")]
    assert calls["count"] == 1


def test_configure_playwright_context_async_registers_routes_blocks_websockets_and_cleans_up(monkeypatch):
    registered: dict[str, object] = {}
    closed_clients: list[bool] = []
    real_policy_async_client = network.policy_async_client

    def spy_client(**kwargs):
        client = real_policy_async_client(**kwargs)
        orig_aclose = client.aclose

        async def wrapped_aclose():
            closed_clients.append(True)
            return await orig_aclose()

        client.aclose = wrapped_aclose
        return client

    monkeypatch.setattr(network, "policy_async_client", spy_client)

    class FakeContext:
        def __init__(self) -> None:
            self.close_listeners = []

        def on(self, event, cb):
            if event == "close":
                self.close_listeners.append(cb)

        async def route(self, pattern, handler):
            registered["route"] = (pattern, handler)

        async def route_web_socket(self, pattern, handler):
            registered["ws"] = (pattern, handler)

    async def run():
        ctx = FakeContext()
        close_routes = await configure_playwright_context_async(ctx)
        assert registered["route"][0] == "**/*"
        assert registered["ws"] == ("**/*", enforce_playwright_websocket_async)

        ws_events: list[tuple[str, str, dict]] = []

        class FakeWebSocketRoute:
            def __init__(self, url: str):
                self.url = url

            async def close(self, **kwargs):
                ws_events.append(("close", self.url, kwargs))

            async def connect_to_server(self):
                ws_events.append(("connect", self.url, {}))

        await enforce_playwright_websocket_async(FakeWebSocketRoute("ws://127.0.0.1:18080/ws-canary"))
        await enforce_playwright_websocket_async(FakeWebSocketRoute("wss://example.com/socket"))
        assert [e[0] for e in ws_events] == ["close", "close"]
        assert all(e[0] != "connect" for e in ws_events)

        await close_routes()
        await close_routes()
        assert len(closed_clients) == 1

    asyncio.run(run())


def test_configure_playwright_context_async_closes_client_on_setup_failure(monkeypatch):
    closed_clients: list[bool] = []
    real_policy_async_client = network.policy_async_client

    def spy_client(**kwargs):
        client = real_policy_async_client(**kwargs)
        orig_aclose = client.aclose

        async def wrapped_aclose():
            closed_clients.append(True)
            return await orig_aclose()

        client.aclose = wrapped_aclose
        return client

    monkeypatch.setattr(network, "policy_async_client", spy_client)

    class FailingContext:
        async def route(self, pattern, handler):
            raise RuntimeError("route registration failed")

    async def run():
        with pytest.raises(RuntimeError, match="route registration failed"):
            await configure_playwright_context_async(FailingContext())

    asyncio.run(run())
    assert len(closed_clients) == 1


def test_configure_playwright_context_async_cancels_inflight_routes_on_teardown(monkeypatch):
    started = asyncio.Event()
    stream_closed = asyncio.Event()

    class HangingStream(httpx.AsyncByteStream):
        async def __aiter__(self):
            started.set()
            await asyncio.sleep(30.0)
            yield b"never"

        async def aclose(self):
            stream_closed.set()

    async def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, stream=HangingStream())

    monkeypatch.setattr(
        network,
        "policy_async_client",
        lambda **kwargs: policy_async_client(transport=httpx.MockTransport(handler), **kwargs),
    )

    class FakeContext:
        def __init__(self) -> None:
            self.route_handler = None

        async def route(self, pattern, handler):
            self.route_handler = handler

        async def route_web_socket(self, pattern, handler):
            pass

    async def run():
        ctx = FakeContext()
        close_routes = await configure_playwright_context_async(ctx)
        route = _FakeAsyncRoute()
        task = asyncio.create_task(
            ctx.route_handler(
                route,
                SimpleNamespace(url="https://93.184.216.34/hang", resource_type="xhr", headers={}),
            )
        )
        await asyncio.wait_for(started.wait(), timeout=2.0)
        await close_routes()
        with pytest.raises(asyncio.CancelledError):
            await task
        await asyncio.wait_for(stream_closed.wait(), timeout=2.0)

    asyncio.run(run())


def test_async_loopback_concurrent_routing_and_asset_filtering_regression(monkeypatch):
    """Regression test: fails if asset aborting or concurrent async routing is reverted."""
    delay_s = 0.06
    in_flight_lock = threading.Lock()
    state = {"active": 0, "max_active": 0, "paths": []}

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            with in_flight_lock:
                state["active"] += 1
                state["max_active"] = max(state["max_active"], state["active"])
                state["paths"].append(self.path)
            try:
                time.sleep(delay_s)
                if self.path == "/redirect-cookie":
                    self.send_response(302)
                    self.send_header("Location", "/after-redirect")
                    self.send_header("Set-Cookie", "hop_tok=from-redirect; Path=/")
                    self.end_headers()
                    return
                body = f"OK:{self.path}".encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("X-Seen-Cookie", self.headers.get("Cookie", ""))
                self.send_header("Set-Cookie", f"sub={self.path}; Path=/")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
            finally:
                with in_flight_lock:
                    state["active"] -= 1

        def log_message(self, *_args):
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()

    # Route synthetic public hostname to local loopback server while keeping DNS pinning active.
    monkeypatch.setattr(network, "resolve_allowed_ips", lambda host, p, require_resolution=False: ["127.0.0.1"])

    class FakeContext:
        def __init__(self) -> None:
            self.route_handler = None

        async def route(self, pattern, handler):
            self.route_handler = handler

        async def route_web_socket(self, pattern, handler):
            pass

        async def cookies(self, urls):
            return [{"name": "ctx", "value": "base"}]

    async def run():
        ctx = FakeContext()
        close_routes = await configure_playwright_context_async(ctx)
        try:
            essential_reqs = [
                SimpleNamespace(url=f"http://pw-async.example:{port}/api/{i}", resource_type="xhr", headers={})
                for i in range(6)
            ]
            blocked_reqs = [
                SimpleNamespace(url=f"http://pw-async.example:{port}/img/{i}.png", resource_type="image", headers={})
                for i in range(6)
            ] + [
                SimpleNamespace(url=f"http://pw-async.example:{port}/css/{i}.css", resource_type="stylesheet", headers={})
                for i in range(4)
            ] + [
                SimpleNamespace(url=f"http://pw-async.example:{port}/font/{i}.woff2", resource_type="font", headers={})
                for i in range(4)
            ]

            essential_routes = [_FakeAsyncRoute() for _ in essential_reqs]
            blocked_routes = [_FakeAsyncRoute() for _ in blocked_reqs]

            t0 = time.monotonic()
            await asyncio.gather(
                *(ctx.route_handler(r, q) for r, q in zip(essential_routes, essential_reqs)),
                *(ctx.route_handler(r, q) for r, q in zip(blocked_routes, blocked_reqs)),
            )
            elapsed = time.monotonic() - t0

            # All non-essential assets must abort without hitting the server.
            assert all(r.events == [("abort", "blockedbyclient")] for r in blocked_routes)
            assert all(not p.startswith(("/img/", "/css/", "/font/")) for p in state["paths"])

            # All essential requests must fulfill concurrently (not serialized).
            assert all(len(r.events) == 1 and r.events[0][0] == "fulfill" for r in essential_routes)
            assert state["max_active"] >= 3, f"expected concurrent async fetches, got max_active={state['max_active']}"
            assert elapsed < delay_s * len(essential_reqs) * 0.7, (
                f"expected concurrent timing (<{delay_s * len(essential_reqs) * 0.7:.3f}s), got {elapsed:.3f}s"
            )

            # Set-Cookie from redirect hop reaches hop 2, but never leaks to subsequent requests.
            redir_route = _FakeAsyncRoute()
            await ctx.route_handler(
                redir_route,
                SimpleNamespace(url=f"http://pw-async.example:{port}/redirect-cookie", resource_type="xhr", headers={}),
            )
            assert redir_route.events[0][0] == "fulfill"
            assert redir_route.events[0][1]["headers"]["x-seen-cookie"] == "ctx=base; hop_tok=from-redirect"

            after_route = _FakeAsyncRoute()
            await ctx.route_handler(
                after_route,
                SimpleNamespace(url=f"http://pw-async.example:{port}/api/after", resource_type="xhr", headers={}),
            )
            assert after_route.events[0][0] == "fulfill"
            assert after_route.events[0][1]["headers"]["x-seen-cookie"] == "ctx=base"
        finally:
            await close_routes()

    try:
        asyncio.run(run())
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=2.0)


@pytest.mark.usefixtures("mock_public_dns")
def test_xianyu_extract_via_browser_uses_async_playwright_and_captures_mtop_json(monkeypatch):
    closed_contexts: list[bool] = []
    routed_patterns: list[str] = []
    ws_patterns: list[str] = []

    class FakeResponse:
        def __init__(self, url: str, payload: dict) -> None:
            self.url = url
            self._payload = payload
            self.headers = {"content-type": "application/json"}

        async def json(self):
            return self._payload

    class FakePage:
        def __init__(self) -> None:
            self._listeners: dict[str, list] = {}

        def on(self, event: str, cb) -> None:
            self._listeners.setdefault(event, []).append(cb)

        async def goto(self, target_url: str, **_k) -> None:
            detail_resp = FakeResponse(
                f"https://h5api.m.goofish.com/h5/{xianyu.MTOP_DETAIL_H5}/1.0/",
                {
                    "ret": ["SUCCESS::调用成功"],
                    "data": {
                        "itemDO": {
                            "itemId": "1101224115545",
                            "title": "异步浏览器抓取测试",
                            "videoPlayInfo": {
                                "playUrl": "https://cloud.video.taobao.com/play/u/1/p/1/e/6/t/1/sd.mp4",
                                "mtsVid": "778899",
                            },
                        }
                    },
                },
            )
            hd_resp = FakeResponse(
                f"https://h5api.m.goofish.com/h5/{xianyu.MTOP_VIDEO_QUERY}/1.0/",
                {
                    "ret": ["SUCCESS::调用成功"],
                    "data": {
                        "cdnVideo": {
                            "resources": [
                                {"video_url": "https://cloud.video.taobao.com/play/u/1/p/1/e/6/t/1/hd.mp4"}
                            ]
                        }
                    },
                },
            )
            for cb in self._listeners.get("response", []):
                asyncio.create_task(cb(detail_resp))
                asyncio.create_task(cb(hd_resp))

        async def evaluate(self, _script: str):
            return ""

        async def wait_for_timeout(self, ms: int) -> None:
            await asyncio.sleep(0)

        async def title(self) -> str:
            return "闲鱼"

    class FakeContext:
        async def route(self, pattern: str, handler) -> None:
            routed_patterns.append(pattern)

        async def route_web_socket(self, pattern: str, handler) -> None:
            ws_patterns.append(pattern)

        async def add_init_script(self, _script: str) -> None:
            pass

        async def new_page(self) -> FakePage:
            return FakePage()

        async def close(self) -> None:
            closed_contexts.append(True)

    class FakeBrowser:
        async def new_context(self, **_k) -> FakeContext:
            return FakeContext()

        async def close(self) -> None:
            pass

    class FakePlaywright:
        async def __aenter__(self):
            async def launch(**_k):
                return FakeBrowser()

            return SimpleNamespace(chromium=SimpleNamespace(launch=launch))

        async def __aexit__(self, *_a):
            return False

    import playwright.async_api as pw_async

    monkeypatch.setattr(pw_async, "async_playwright", lambda: FakePlaywright())

    res = xianyu._extract_via_browser(
        "1101224115545",
        "https://www.goofish.com/item?id=1101224115545",
        [],
    )
    assert res is not None and res["ok"] is True
    assert res["direct_url"] == "https://cloud.video.taobao.com/play/u/1/p/1/e/6/t/1/hd.mp4"
    assert res["title"] == "异步浏览器抓取测试"
    assert routed_patterns == ["**/*"]
    assert ws_patterns == ["**/*"]
    assert closed_contexts == [True]


@pytest.mark.usefixtures("mock_public_dns")
def test_douyin_browser_extract_locked_uses_async_playwright_and_cleans_up(monkeypatch):
    closed_contexts: list[bool] = []
    routed_patterns: list[str] = []
    ws_patterns: list[str] = []
    video_url = "https://v5-dy.zjcdn.com/video/tos-cn-v-0001/sample.mp4?mime_type=video_mp4"

    class FakePage:
        url = "https://www.douyin.com/video/7123456789012345678"

        def __init__(self) -> None:
            self._listeners: dict[str, list] = {}

        def on(self, event: str, cb) -> None:
            self._listeners.setdefault(event, []).append(cb)

        async def goto(self, _target_url: str, **_k) -> None:
            resp = SimpleNamespace(url=video_url, headers={"content-type": "video/mp4"})
            for cb in self._listeners.get("response", []):
                cb(resp)

        async def evaluate(self, script: str):
            if "og:title" in script:
                return "抖音异步测试视频 - 抖音"
            return []

        async def content(self) -> str:
            return ""

        async def wait_for_timeout(self, ms: int) -> None:
            await asyncio.sleep(0)

    class FakeContext:
        async def route(self, pattern: str, handler) -> None:
            routed_patterns.append(pattern)

        async def route_web_socket(self, pattern: str, handler) -> None:
            ws_patterns.append(pattern)

        async def add_init_script(self, _script: str) -> None:
            pass

        async def new_page(self) -> FakePage:
            return FakePage()

        async def close(self) -> None:
            closed_contexts.append(True)

    class FakeBrowser:
        async def new_context(self, **_k) -> FakeContext:
            return FakeContext()

        async def close(self) -> None:
            pass

    class FakePlaywright:
        async def __aenter__(self):
            async def launch(**_k):
                return FakeBrowser()

            return SimpleNamespace(chromium=SimpleNamespace(launch=launch))

        async def __aexit__(self, *_a):
            return False

    import playwright.async_api as pw_async

    monkeypatch.setattr(pw_async, "async_playwright", lambda: FakePlaywright())

    async def fake_verify_async(u: str, page=None) -> bool:
        return u == video_url

    monkeypatch.setattr(douyin_browser, "_verify_async", fake_verify_async)

    res = douyin_browser._extract_locked("https://www.douyin.com/video/7123456789012345678")
    assert res["ok"] is True
    assert res["direct_url"] == video_url
    assert res["title"] == "抖音异步测试视频"
    assert routed_patterns == ["**/*"]
    assert ws_patterns == ["**/*"]
    assert closed_contexts == [True]
