"""Preview credentials and connection lifetimes; synthetic cookies, no network."""

from __future__ import annotations

import asyncio
import os
from types import SimpleNamespace

import httpx
import pytest
from fastapi import HTTPException, Request

from app import cookies as cookies_mod, preview
from app.cookies import CookieOpts, MAX_COOKIE_FILE_BYTES, cookie_scope
from app.jobs import JobStore
from app.network import policy_async_client
from app.resources import CapacityLimiter, SlidingWindowRateLimiter


pytestmark = pytest.mark.usefixtures("mock_public_dns")


MP4 = b"\x00\x00\x00\x18ftypisom" + b"\x00" * 12


class TrackedStream(httpx.AsyncByteStream):
    def __init__(self, content=MP4):
        self.content = content
        self.closed = False

    async def __aiter__(self):
        yield self.content

    async def aclose(self):
        # Exercise cleanup under Starlette's cancelled task-group scope too.
        await asyncio.sleep(0)
        self.closed = True


def request(method="GET", range_header=None, *, asgi_version="2.4"):
    return Request({
        "type": "http", "method": method, "scheme": "http", "path": "/api/preview",
        "query_string": b"", "client": ("synthetic-client", 123),
        "headers": [] if range_header is None else [(b"range", range_header.encode())],
        "asgi": {"version": "3.0", "spec_version": asgi_version},
    })


async def consume(response):
    chunks = [chunk async for chunk in response.body_iterator]
    if response.background is not None:
        await response.background()
    return b"".join(chunks)


@pytest.fixture
def harness(monkeypatch, tmp_path):
    store = JobStore(download_dir=tmp_path, cookie_upload_dir=tmp_path)
    limiter = CapacityLimiter(4)
    clients = []
    monkeypatch.setattr(preview, "STORE", store)
    monkeypatch.setattr(preview, "PREVIEW_ADMISSION", limiter)
    monkeypatch.setattr(preview, "PREVIEW_RATE", SlidingWindowRateLimiter(1000))
    monkeypatch.setattr(preview, "_ACTIVE_PREVIEWS", set())
    monkeypatch.setattr(preview, "_CLIENT", None)
    with cookies_mod._COOKIE_CACHE_LOCK:
        cookies_mod._COOKIE_CACHE.clear()

    def install(handler):
        def new_client(**kwargs):
            client = policy_async_client(transport=httpx.MockTransport(handler), **kwargs)
            clients.append(client)
            return client
        monkeypatch.setattr(preview, "policy_async_client", new_client)

    def cookie_file(name, rows):
        path = tmp_path / f"{name}.txt"
        path.write_text("# Netscape HTTP Cookie File\n" + rows)
        return str(path)

    def job(url="https://media.test/video.mp4", **extra):
        return store.create(
            page_url="https://www.douyin.com/video/7321000000000000001",
            title="Synthetic", ext="mp4", filesize=None, thumbnail=None,
            extractor="share-page", platform="Douyin", direct_url=url, extra=extra,
        )

    yield SimpleNamespace(
        install=install, cookie_file=cookie_file, job=job, clients=clients, limiter=limiter,
    )
    asyncio.run(preview.close_client())


def cookies_seen(request):
    raw = request.headers.get("cookie", "")
    return set(raw.split("; ")) if raw else set()


def test_redirects_recheck_host_path_secure_and_response_cookies(harness):
    cookiefile = harness.cookie_file("scoped", (
        ".media.test\tTRUE\t/\tFALSE\t4102444800\tdomain\tfake-root\n"
        "media.test\tFALSE\t/\tFALSE\t4102444800\thost\tfake-host\n"
        "media.test\tFALSE\t/private\tFALSE\t4102444800\tprivate\tfake-private\n"
        ".media.test\tTRUE\t/\tTRUE\t4102444800\tsecure\tfake-secure\n"
    ))
    urls = [
        "https://media.test/private/start", "https://media.test/public/next",
        "https://sub.media.test/next", "http://media.test/public/next",
        "https://unrelated.test/next", "https://media.test/private/final",
    ]
    seen = []
    stream = TrackedStream()

    def handler(req):
        index = len(seen)
        seen.append((str(req.url), cookies_seen(req)))
        if index + 1 < len(urls):
            headers = {"Location": urls[index + 1]}
            if index == 0:
                headers["Set-Cookie"] = "fresh=fake-response; Path=/private; Secure"
            return httpx.Response(302, headers=headers)
        return httpx.Response(200, stream=stream)

    harness.install(handler)
    item = harness.job(urls[0], cookiefile=cookiefile, http_headers={"cOoKiE": "unscoped=must-not-leak"})

    async def scenario():
        response = await preview.preview(request(), item.id)
        assert harness.limiter.active == 1
        assert await consume(response) == MP4
        assert stream.closed
        assert len(harness.clients) == 1
        assert not harness.clients[0].is_closed
        assert len(harness.clients[0].cookies) == 0
        assert harness.limiter.active == 0

    asyncio.run(scenario())
    root = {"domain=fake-root", "host=fake-host"}
    assert seen == list(zip(urls, [
        root | {"private=fake-private", "secure=fake-secure"},
        root | {"secure=fake-secure"},
        {"domain=fake-root", "secure=fake-secure"},
        root, set(),
        root | {"private=fake-private", "secure=fake-secure", "fresh=fake-response"},
    ]))


def test_different_jobs_do_not_share_uploaded_or_response_cookies(harness):
    file_a = harness.cookie_file("a", "media.test\tFALSE\t/\tTRUE\t4102444800\tsid\tfake-a\n")
    file_b = harness.cookie_file("b", "media.test\tFALSE\t/\tTRUE\t4102444800\tsid\tfake-b\n")
    seen = {}
    streams = []

    def handler(req):
        name = req.url.params["job"]
        seen[(name, req.url.path)] = cookies_seen(req)
        if req.url.path == "/start":
            return httpx.Response(302, headers={
                "Location": f"https://media.test/final?job={name}",
                "Set-Cookie": f"fresh=fake-{name}; Path=/; Secure",
            })
        stream = TrackedStream()
        streams.append(stream)
        return httpx.Response(200, stream=stream)

    harness.install(handler)
    items = [
        harness.job("https://media.test/start?job=a", cookiefile=file_a),
        harness.job("https://media.test/start?job=b", cookiefile=file_b),
        harness.job("https://media.test/start?job=anonymous"),
    ]

    async def scenario():
        # An unrelated ambient context must not supply cookies for the anonymous job.
        with cookie_scope(CookieOpts(cookiefile=file_a)):
            responses = await asyncio.gather(*(preview.preview(request(), item.id) for item in items))
        assert harness.limiter.active == 3
        assert len(harness.clients) == 1
        assert await asyncio.gather(*(consume(response) for response in responses)) == [MP4] * 3
        assert not harness.clients[0].is_closed
        assert len(harness.clients[0].cookies) == 0
        assert all(stream.closed for stream in streams)
        assert harness.limiter.active == 0

    asyncio.run(scenario())
    for name in ("a", "b", "anonymous"):
        initial = {f"sid=fake-{name}"} if name != "anonymous" else set()
        assert seen[(name, "/start")] == initial
        assert seen[(name, "/final")] == initial | {f"fresh=fake-{name}"}


def test_head_uses_preview_target_and_closes_upstream(harness):
    stream = TrackedStream(b"x")
    seen = []

    def handler(req):
        seen.append(req)
        return httpx.Response(206, headers={"Content-Range": "bytes 0-0/1234", "Content-Length": "1"}, stream=stream)

    harness.install(handler)
    item = harness.job("https://media.test/wrong.mp4", preview_direct_url="https://media.test/preview.mp4")

    async def scenario():
        response = await preview.preview(request("HEAD"), item.id)
        assert response.status_code == 200
        assert response.headers["content-length"] == "1234"
        assert "content-range" not in response.headers
        assert stream.closed and not harness.clients[0].is_closed
        assert harness.limiter.active == 0

    asyncio.run(scenario())
    assert str(seen[0].url) == "https://media.test/preview.mp4"
    assert seen[0].method == "GET" and seen[0].headers["range"] == "bytes=0-0"
    assert seen[0].headers["accept-encoding"] == "identity"


@pytest.mark.parametrize("kind", ["status", "oversized", "connect", "cookiefile"])
def test_upstream_errors_close_clients_and_release_lease(harness, tmp_path, kind):
    stream = TrackedStream()

    def handler(req):
        if kind == "connect":
            raise httpx.ConnectError("synthetic failure", request=req)
        headers = {"Content-Length": str(preview.MAX_PREVIEW_BYTES + 1)} if kind == "oversized" else {}
        return httpx.Response(403 if kind == "status" else 200, headers=headers, stream=stream)

    harness.install(handler)
    extra = {}
    if kind == "cookiefile":
        path = tmp_path / "oversized.txt"
        path.write_bytes(b"#" * (MAX_COOKIE_FILE_BYTES + 1))
        extra["cookiefile"] = str(path)
    item = harness.job(**extra)

    async def scenario():
        with pytest.raises(HTTPException) as error:
            await preview.preview(request(), item.id)
        assert error.value.status_code == 502
        assert harness.limiter.active == 0
        if kind == "cookiefile":
            assert harness.clients == []
        else:
            assert len(harness.clients) == 1
            assert not harness.clients[0].is_closed
        if kind not in {"connect", "cookiefile"}:
            assert stream.closed

    asyncio.run(scenario())


@pytest.mark.parametrize("kind,status", [("unavailable", 415), ("blocked", 403), ("range", 416)])
def test_rejected_preview_releases_lease_without_opening_client(harness, kind, status):
    def unexpected(req):
        raise AssertionError("Rejected previews must not contact an upstream")

    harness.install(unexpected)
    item = harness.job(
        "https://www.netflix.com/title/1" if kind == "blocked" else "https://media.test/video.mp4",
        preview_available=False if kind == "unavailable" else True,
        cookies_from_browser="chrome" if kind == "unavailable" else None,
    )

    async def scenario():
        req = request(range_header="bytes=9-1" if kind == "range" else None)
        if kind == "unavailable":
            response = await preview.preview(req, item.id)
            assert response.status_code == status
        else:
            with pytest.raises(HTTPException) as error:
                await preview.preview(req, item.id)
            assert error.value.status_code == status
        assert harness.limiter.active == 0 and harness.clients == []

    asyncio.run(scenario())


def test_cancellation_while_opening_upstream_closes_client(harness):
    async def scenario():
        entered = asyncio.Event()

        async def handler(req):
            entered.set()
            await asyncio.Event().wait()

        harness.install(handler)
        item = harness.job()
        task = asyncio.create_task(preview.preview(request(), item.id))
        await entered.wait()
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert len(harness.clients) == 1 and not harness.clients[0].is_closed
        assert harness.limiter.active == 0
        assert len(preview._ACTIVE_PREVIEWS) == 0

    asyncio.run(scenario())


def test_cancellation_while_streaming_closes_response_and_keeps_pooled_client(harness):
    async def scenario():
        entered = asyncio.Event()

        class BlockingStream(TrackedStream):
            async def __aiter__(self):
                yield MP4
                entered.set()
                await asyncio.Event().wait()
                yield b"unreachable"

        stream = BlockingStream()
        harness.install(lambda req: httpx.Response(200, stream=stream))
        response = await preview.preview(request(), harness.job().id)
        task = asyncio.create_task(consume(response))
        await entered.wait()
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert stream.closed and not harness.clients[0].is_closed
        assert harness.limiter.active == 0

    asyncio.run(scenario())


@pytest.mark.parametrize("disconnect", [False, True])
def test_asgi_disconnect_or_header_send_failure_always_closes_upstream(harness, disconnect):
    async def scenario():
        stream = TrackedStream()
        harness.install(lambda req: httpx.Response(200, stream=stream))
        req = request(asgi_version="2.3" if disconnect else "2.4")
        response = await preview.preview(req, harness.job().id)

        async def receive():
            return {"type": "http.disconnect"}

        async def send(message):
            if not disconnect:
                raise OSError("synthetic disconnected socket")
            await asyncio.sleep(0)

        if disconnect:
            await response(req.scope, receive, send)
        else:
            with pytest.raises(Exception):
                await response(req.scope, receive, send)
        assert stream.closed and not harness.clients[0].is_closed
        assert harness.limiter.active == 0

    asyncio.run(scenario())


def test_range_requests_reuse_pooled_client_and_close_client_shuts_down(harness):
    streams = []

    def handler(req):
        stream = TrackedStream(MP4[:8])
        streams.append(stream)
        return httpx.Response(206, headers={"Content-Range": "bytes 0-7/24", "Content-Length": "8"}, stream=stream)

    harness.install(handler)
    item = harness.job()

    async def scenario():
        for _ in range(5):
            response = await preview.preview(request(range_header="bytes=0-7"), item.id)
            assert await consume(response) == MP4[:8]
        assert len(harness.clients) == 1
        assert not harness.clients[0].is_closed
        assert all(s.closed for s in streams)

        # Open an active transfer and verify close_client() closes both it and the pooled client.
        active_response = await preview.preview(request(range_header="bytes=0-7"), item.id)
        assert harness.limiter.active == 1
        await preview.close_client()
        assert harness.clients[0].is_closed
        assert preview._CLIENT is None
        assert streams[-1].closed
        assert harness.limiter.active == 0
        # Calling background cleanup after close_client is idempotent.
        if active_response.background is not None:
            await active_response.background()

        # Subsequent request lazily creates a fresh pooled client.
        response2 = await preview.preview(request(range_header="bytes=0-7"), item.id)
        assert await consume(response2) == MP4[:8]
        assert len(harness.clients) == 2
        assert not harness.clients[1].is_closed

    asyncio.run(scenario())


def test_redirect_intermediate_streams_closed_and_limits_enforced(harness):
    intermediate_streams = []

    def loop_handler(req):
        hop = int(req.url.params.get("hop", "0"))
        stream = TrackedStream(b"redirect-body")
        intermediate_streams.append(stream)
        return httpx.Response(302, headers={"Location": f"https://media.test/video?hop={hop + 1}"}, stream=stream)

    harness.install(loop_handler)
    item = harness.job("https://media.test/video?hop=0")

    async def scenario_loop():
        with pytest.raises(HTTPException) as error:
            await preview.preview(request(), item.id)
        assert error.value.status_code == 502
        assert len(intermediate_streams) == preview._MAX_REDIRECTS + 1
        assert all(s.closed for s in intermediate_streams)
        assert harness.limiter.active == 0

    asyncio.run(scenario_loop())


@pytest.mark.parametrize("location", ["https://www.netflix.com/title/1", "file:///etc/passwd"])
def test_redirect_to_blocked_host_or_invalid_scheme_rejected(harness, location):
    redirect_stream = TrackedStream(b"redirect-body")

    def handler(req):
        return httpx.Response(302, headers={"Location": location}, stream=redirect_stream)

    harness.install(handler)
    item = harness.job("https://media.test/start")

    async def scenario():
        with pytest.raises(HTTPException) as error:
            await preview.preview(request(), item.id)
        assert error.value.status_code == (403 if "netflix" in location else 502)
        assert redirect_stream.closed
        assert harness.limiter.active == 0

    asyncio.run(scenario())


def test_cookie_cache_parses_once_and_invalidates_on_mtime_or_size_change(harness, monkeypatch):
    cookiefile = harness.cookie_file("cached", "media.test\tFALSE\t/\tTRUE\t4102444800\tsid\tv1\n")
    seen_cookies = []

    def handler(req):
        seen_cookies.append(cookies_seen(req))
        return httpx.Response(200, stream=TrackedStream())

    harness.install(handler)
    item = harness.job("https://media.test/video.mp4", cookiefile=cookiefile)

    parse_calls = 0
    orig_parse = cookies_mod._parse_netscape_cookies

    def counted_parse(data):
        nonlocal parse_calls
        parse_calls += 1
        return orig_parse(data)

    monkeypatch.setattr(cookies_mod, "_parse_netscape_cookies", counted_parse)

    async def scenario():
        # Repeated Range requests with an unchanged file parse only once.
        for i in range(5):
            resp = await preview.preview(request(range_header=f"bytes={i*4}-{i*4+3}"), item.id)
            assert await consume(resp) == MP4
        assert parse_calls == 1
        assert seen_cookies == [{"sid=v1"}] * 5

        # Changing size invalidates the cache and triggers a re-parse.
        with open(cookiefile, "w", encoding="utf-8") as fh:
            fh.write("# Netscape HTTP Cookie File\nmedia.test\tFALSE\t/\tTRUE\t4102444800\tsid\tv2-longer\n")
        resp = await preview.preview(request(range_header="bytes=0-3"), item.id)
        assert await consume(resp) == MP4
        assert parse_calls == 2
        assert seen_cookies[-1] == {"sid=v2-longer"}

        # Same size, different mtime invalidates the cache and triggers a re-parse.
        with open(cookiefile, "w", encoding="utf-8") as fh:
            fh.write("# Netscape HTTP Cookie File\nmedia.test\tFALSE\t/\tTRUE\t4102444800\tsid\tv3-longer\n")
        st = os.stat(cookiefile)
        os.utime(cookiefile, ns=(st.st_atime_ns, st.st_mtime_ns + 1_000_000))
        resp = await preview.preview(request(range_header="bytes=0-3"), item.id)
        assert await consume(resp) == MP4
        assert parse_calls == 3
        assert seen_cookies[-1] == {"sid=v3-longer"}

    asyncio.run(scenario())


def test_preview_cookie_loading_uses_to_thread_only_when_cookiefile_set(harness, monkeypatch):
    cookiefile = harness.cookie_file("threaded", "media.test\tFALSE\t/\tTRUE\t4102444800\tsid\tok\n")
    harness.install(lambda req: httpx.Response(200, stream=TrackedStream()))

    to_thread_calls = []
    orig_to_thread = asyncio.to_thread

    async def spy_to_thread(func, *args, **kwargs):
        to_thread_calls.append(func)
        return await orig_to_thread(func, *args, **kwargs)

    monkeypatch.setattr(preview.asyncio, "to_thread", spy_to_thread)

    async def scenario():
        anon_item = harness.job("https://media.test/anon.mp4")
        resp = await preview.preview(request(), anon_item.id)
        assert await consume(resp) == MP4
        assert to_thread_calls == []

        auth_item = harness.job("https://media.test/auth.mp4", cookiefile=cookiefile)
        resp2 = await preview.preview(request(), auth_item.id)
        assert await consume(resp2) == MP4
        assert to_thread_calls == [preview.httpx_cookie_jar]

    asyncio.run(scenario())


def test_preview_reuses_one_simulated_http_connection_and_cookie_parse(harness, monkeypatch):
    from httpcore._backends.mock import AsyncMockBackend, AsyncMockStream

    cookiefile = harness.cookie_file("pooled", "media.test\tFALSE\t/\tFALSE\t4102444800\tsid\tkeepalive\n")
    parse_calls = 0
    connections = 0
    sent = []
    wire_response = (b"HTTP/1.1 206 Partial Content\r\nContent-Type: video/mp4\r\n"
                     b"Content-Range: bytes 0-23/24\r\nContent-Length: 24\r\n\r\n" + MP4)
    original_parse = cookies_mod._parse_netscape_cookies

    class WireStream(AsyncMockStream):
        async def write(self, buffer, timeout=None):
            sent.append(buffer)

    class WireBackend(AsyncMockBackend):
        async def connect_tcp(self, *args, **kwargs):
            nonlocal connections
            connections += 1
            return WireStream([wire_response] * 20)

    def new_client(**kwargs):
        transport = httpx.AsyncHTTPTransport()
        transport._pool._network_backend = WireBackend([])
        return policy_async_client(transport=transport, **kwargs)

    def counted_parse(data):
        nonlocal parse_calls
        parse_calls += 1
        return original_parse(data)

    monkeypatch.setattr(preview, "policy_async_client", new_client)
    monkeypatch.setattr(cookies_mod, "_parse_netscape_cookies", counted_parse)
    item = harness.job("http://media.test/video.mp4", cookiefile=cookiefile)

    async def scenario():
        try:
            for _ in range(20):
                response = await preview.preview(request(range_header="bytes=0-23"), item.id)
                assert await consume(response) == MP4
            assert connections == 1
            assert parse_calls == 1
            assert b"".join(sent).lower().count(b"cookie: sid=keepalive") == 20
        finally:
            await preview.close_client()

    asyncio.run(scenario())


def test_cookie_cache_observes_atomic_replacement_with_same_size_and_mtime(harness, tmp_path):
    path = harness.cookie_file("replace", "media.test\tFALSE\t/\tTRUE\t4102444800\tsid\tv1\n")
    opts = CookieOpts(cookiefile=path)
    assert [cookie.value for cookie in cookies_mod.httpx_cookie_jar(opts)] == ["v1"]
    st = os.stat(path)
    replacement = tmp_path / "replacement.txt"
    with open(path, "rb") as source:
        replacement.write_bytes(source.read().replace(b"v1", b"v2"))
    os.utime(replacement, ns=(st.st_atime_ns, st.st_mtime_ns))
    os.replace(replacement, path)
    assert [cookie.value for cookie in cookies_mod.httpx_cookie_jar(opts)] == ["v2"]


def test_cross_origin_preview_redirect_strips_custom_credentials(harness):
    seen = []

    def handler(req):
        seen.append(req)
        if len(seen) == 1:
            return httpx.Response(302, headers={"Location": "https://other.test/media"})
        return httpx.Response(200, stream=TrackedStream())

    harness.install(handler)
    item = harness.job(http_headers={
        "Authorization": "Bearer synthetic",
        "X-Api-Key": "synthetic",
        "Referer": "https://media.test/private?token=synthetic",
    })

    async def scenario():
        assert await consume(await preview.preview(request(), item.id)) == MP4

    asyncio.run(scenario())
    assert seen[0].headers["x-api-key"] == "synthetic"
    assert "authorization" not in seen[1].headers and "x-api-key" not in seen[1].headers
    assert seen[1].headers["referer"] == "https://media.test/"
    assert seen[1].headers["range"] == seen[0].headers["range"]


def test_shutdown_during_open_closes_late_response_and_lease(harness):
    async def scenario():
        entered = asyncio.Event()
        deliver = asyncio.Event()
        stream = TrackedStream()

        async def handler(req):
            entered.set()
            await deliver.wait()
            return httpx.Response(200, stream=stream)

        harness.install(handler)
        item = harness.job()
        task = asyncio.create_task(preview.preview(request(), item.id))
        await entered.wait()
        try:
            await preview.close_client()
        finally:
            deliver.set()
        with pytest.raises(HTTPException) as raised:
            await task
        assert raised.value.status_code == 502
        assert stream.closed and harness.limiter.active == 0

    asyncio.run(scenario())


@pytest.mark.parametrize("method", ["GET", "HEAD"])
@pytest.mark.parametrize("content_range", ["bytes */128", None])
def test_upstream_416_forwards_content_range_and_cleans_up(harness, method, content_range):
    stream = TrackedStream(b"")
    headers = {"Content-Range": content_range} if content_range else {}

    def handler(req):
        return httpx.Response(416, headers=headers, stream=stream)

    harness.install(handler)
    item = harness.job()

    async def scenario():
        with pytest.raises(HTTPException) as error:
            await preview.preview(request(method, range_header="bytes=500-600"), item.id)
        assert error.value.status_code == 416
        if content_range:
            assert error.value.headers == {"Content-Range": content_range}
        else:
            assert not error.value.headers
        assert stream.closed and not harness.clients[0].is_closed
        assert harness.limiter.active == 0

    asyncio.run(scenario())


@pytest.mark.parametrize("method", ["GET", "HEAD"])
def test_local_416_includes_content_range_and_releases_lease(harness, tmp_path, method):
    def unexpected(req):
        raise AssertionError("Local preview must not contact an upstream")

    harness.install(unexpected)
    local_file = tmp_path / "local.mp4"
    local_file.write_bytes(MP4 * 4)
    total = len(MP4) * 4
    item = harness.job()
    item.filepath = str(local_file)

    async def scenario():
        with pytest.raises(HTTPException) as error:
            await preview.preview(request(method, range_header=f"bytes={total}-{total + 10}"), item.id)
        assert error.value.status_code == 416
        assert error.value.headers == {"Content-Range": f"bytes */{total}"}
        assert harness.limiter.active == 0 and harness.clients == []

    asyncio.run(scenario())


def test_head_416_returns_empty_body_and_content_range_over_http(harness, tmp_path):
    from fastapi import FastAPI
    from fastapi.testclient import TestClient

    app = FastAPI()
    app.include_router(preview.router)
    client = TestClient(app)

    # Local HEAD 416
    local_file = tmp_path / "head_local.mp4"
    local_file.write_bytes(MP4)
    local_item = harness.job()
    local_item.filepath = str(local_file)
    res_local = client.head(f"/api/preview?job={local_item.id}", headers={"Range": "bytes=999-1000"})
    assert res_local.status_code == 416
    assert res_local.headers["content-range"] == f"bytes */{len(MP4)}"
    assert res_local.content == b""
    assert harness.limiter.active == 0

    # Upstream HEAD 416
    stream = TrackedStream(b"")
    harness.install(lambda req: httpx.Response(416, headers={"Content-Range": "bytes */512"}, stream=stream))
    upstream_item = harness.job()
    res_up = client.head(f"/api/preview?job={upstream_item.id}", headers={"Range": "bytes=999-1000"})
    assert res_up.status_code == 416
    assert res_up.headers["content-range"] == "bytes */512"
    assert res_up.content == b""
    assert stream.closed and not harness.clients[0].is_closed
    assert harness.limiter.active == 0


@pytest.mark.parametrize(
    "req_range,content_range,expected_status,expect_content_range",
    [
        (None, f"bytes 0-{len(MP4) - 1}/{len(MP4)}", 200, False),
        (None, f"bytes 0-{len(MP4) - 1}/{len(MP4) + 100}", 206, True),
        (None, f"bytes 0-{len(MP4) - 1}/*", 206, True),
        (f"bytes=0-{len(MP4) - 1}", f"bytes 0-{len(MP4) - 1}/{len(MP4)}", 206, True),
    ],
)
def test_upstream_get_206_normalization(
    harness, req_range, content_range, expected_status, expect_content_range
):
    stream = TrackedStream(MP4)
    seen = []

    def handler(req):
        seen.append(req)
        return httpx.Response(
            206,
            headers={"Content-Range": content_range, "Content-Length": str(len(MP4))},
            stream=stream,
        )

    harness.install(handler)
    item = harness.job()

    async def scenario():
        response = await preview.preview(request("GET", range_header=req_range), item.id)
        assert response.status_code == expected_status
        if expect_content_range:
            assert response.headers["content-range"] == content_range
        else:
            assert "content-range" not in response.headers
        assert response.headers["content-length"] == str(len(MP4))
        assert await consume(response) == MP4
        assert stream.closed and not harness.clients[0].is_closed
        assert harness.limiter.active == 0

    asyncio.run(scenario())
    if req_range is None:
        assert seen[0].headers["range"] == f"bytes=0-{preview.MAX_PREVIEW_BYTES - 1}"


@pytest.mark.parametrize(
    "upstream_headers",
    [
        {"Content-Range": "bytes 0-0/*", "Content-Length": "1"},
        {"Content-Length": "1"},
        {"Content-Range": "bytes 0-0", "Content-Length": "1"},
        {"Content-Range": "bytes 1-0/8", "Content-Length": "1"},
    ],
)
def test_head_probe_unknown_total_omits_content_length_and_range(harness, upstream_headers):
    stream = TrackedStream(b"x")
    harness.install(lambda req: httpx.Response(206, headers=upstream_headers, stream=stream))
    item = harness.job()

    async def scenario():
        response = await preview.preview(request("HEAD"), item.id)
        assert response.status_code == 200
        assert "content-length" not in response.headers
        assert "content-range" not in response.headers
        assert stream.closed and not harness.clients[0].is_closed
        assert harness.limiter.active == 0

    asyncio.run(scenario())


def test_head_bypasses_max_preview_bytes_and_preserves_or_omits_200_length(harness):
    oversized = str(preview.MAX_PREVIEW_BYTES + 1)
    stream1 = TrackedStream(b"")
    harness.install(lambda req: httpx.Response(200, headers={"Content-Length": oversized}, stream=stream1))
    item = harness.job()

    async def scenario_oversized():
        response = await preview.preview(request("HEAD"), item.id)
        assert response.status_code == 200
        assert response.headers["content-length"] == oversized
        assert stream1.closed and not harness.clients[0].is_closed
        assert harness.limiter.active == 0
        await preview.close_client()

    asyncio.run(scenario_oversized())

    stream2 = TrackedStream(b"")
    harness.install(lambda req: httpx.Response(200, headers={}, stream=stream2))

    async def scenario_no_length():
        response = await preview.preview(request("HEAD"), item.id)
        assert response.status_code == 200
        assert "content-length" not in response.headers
        assert stream2.closed and not harness.clients[1].is_closed
        assert harness.limiter.active == 0

    asyncio.run(scenario_no_length())


def test_head_probe_empty_resource_reports_zero_length(harness):
    stream = TrackedStream(b"")
    harness.install(lambda req: httpx.Response(416, headers={"Content-Range": "bytes */0"}, stream=stream))
    item = harness.job()

    response = asyncio.run(preview.preview(request("HEAD"), item.id))
    assert response.status_code == 200
    assert response.headers["content-length"] == "0"
    assert "content-range" not in response.headers
    assert stream.closed and harness.limiter.active == 0


@pytest.mark.parametrize("method", ["GET", "HEAD"])
@pytest.mark.parametrize("content_range,length", [("bytes 9-16/24", "8"), ("bytes 8-15/24", "7")])
def test_declines_mismatching_upstream_range_or_length(harness, method, content_range, length):
    stream = TrackedStream(MP4[:8])
    harness.install(lambda req: httpx.Response(
        206, headers={"Content-Range": content_range, "Content-Length": length}, stream=stream
    ))
    item = harness.job()
    with pytest.raises(HTTPException) as raised:
        asyncio.run(preview.preview(request(method, range_header="bytes=8-15"), item.id))
    assert raised.value.status_code == 502
    assert stream.closed and harness.limiter.active == 0


def test_ranged_head_preserves_206_and_slice_headers(harness):
    stream = TrackedStream(b"0123456789")
    seen = []

    def handler(req):
        seen.append(req)
        return httpx.Response(
            206,
            headers={"Content-Range": "bytes 0-9/1234", "Content-Length": "10"},
            stream=stream,
        )

    harness.install(handler)
    item = harness.job()

    async def scenario():
        response = await preview.preview(request("HEAD", range_header="bytes=0-9"), item.id)
        assert response.status_code == 206
        assert response.headers["content-range"] == "bytes 0-9/1234"
        assert response.headers["content-length"] == "10"
        assert stream.closed and not harness.clients[0].is_closed
        assert harness.limiter.active == 0

    asyncio.run(scenario())
    assert seen[0].headers["range"] == "bytes=0-9"


@pytest.mark.parametrize("range_header,expected_end", [("bytes=0-0", 0), ("bytes=0-1", 1), ("bytes=0-9", 9)])
@pytest.mark.parametrize("total_suffix", ["1024", "*"])
def test_short_start_probes_widen_upstream_range_and_slice_206_response(
    harness, range_header, expected_end, total_suffix
):
    seen = []
    drained = False

    class SplitProbeStream(TrackedStream):
        async def __aiter__(self):
            nonlocal drained
            yield MP4[:8]
            yield MP4[8:16]
            drained = True

    stream = SplitProbeStream()

    def handler(req):
        seen.append(req)
        return httpx.Response(
            206,
            headers={
                "Content-Type": "video/mp4",
                "Content-Range": f"bytes 0-15/{total_suffix}",
                "Content-Length": "16",
            },
            stream=stream,
        )

    harness.install(handler)
    item = harness.job()

    async def scenario():
        response = await preview.preview(request("GET", range_header=range_header), item.id)
        assert response.status_code == 206
        assert response.headers["content-range"] == f"bytes 0-{expected_end}/{total_suffix}"
        assert response.headers["content-length"] == str(expected_end + 1)
        assert await consume(response) == MP4[: expected_end + 1]
        assert drained and stream.closed and not harness.clients[0].is_closed
        assert harness.limiter.active == 0

    asyncio.run(scenario())
    assert seen[0].headers["range"] == "bytes=0-15"


def test_short_start_probes_reuse_single_http_connection_after_draining(harness, monkeypatch):
    from httpcore._backends.mock import AsyncMockBackend, AsyncMockStream

    connections = 0
    wire_head = (
        b"HTTP/1.1 206 Partial Content\r\nContent-Type: video/mp4\r\n"
        b"Content-Range: bytes 0-15/1024\r\nContent-Length: 16\r\n\r\n"
    )
    # Deliver each 16-byte upstream response in two chunks so draining must loop to EOF.
    chunks = [wire_head + MP4[:8], MP4[8:16]] * 3

    class WireStream(AsyncMockStream):
        async def write(self, buffer, timeout=None):
            pass

    class WireBackend(AsyncMockBackend):
        async def connect_tcp(self, *args, **kwargs):
            nonlocal connections
            connections += 1
            return WireStream(chunks)

    def new_client(**kwargs):
        transport = httpx.AsyncHTTPTransport()
        transport._pool._network_backend = WireBackend([])
        return policy_async_client(transport=transport, **kwargs)

    monkeypatch.setattr(preview, "policy_async_client", new_client)
    item = harness.job("http://media.test/video.mp4")

    async def scenario():
        try:
            for rng, expected_len in [("bytes=0-0", 1), ("bytes=0-1", 2), ("bytes=0-9", 10)]:
                response = await preview.preview(request("GET", range_header=rng), item.id)
                assert response.status_code == 206
                assert response.headers["content-length"] == str(expected_len)
                assert await consume(response) == MP4[:expected_len]
            assert connections == 1
            assert harness.limiter.active == 0
        finally:
            await preview.close_client()

    asyncio.run(scenario())


@pytest.mark.parametrize("lead", [b"<", b"[", b"{"])
@pytest.mark.parametrize(
    "suffix",
    [
        b"\x00\x01\x02\x03\xff\xfe\x80\x81\x90\x91\xa0\xa1\xb0\xb1\xc0",
        b"abc\x80\xff0123456789abcdef",
        b"9not_html_or_json_payload",
        b"",
    ],
)
def test_midstream_binary_seeks_at_text_delimiters_succeed(harness, lead, suffix):
    payload = lead + suffix
    start = 100
    end = start + len(payload) - 1
    stream = TrackedStream(payload)

    def handler(req):
        return httpx.Response(
            206,
            headers={
                "Content-Type": "video/mp4",
                "Content-Range": f"bytes {start}-{end}/1024",
                "Content-Length": str(len(payload)),
            },
            stream=stream,
        )

    harness.install(handler)
    item = harness.job()

    async def scenario():
        response = await preview.preview(request("GET", range_header=f"bytes={start}-{end}"), item.id)
        assert response.status_code == 206
        assert await consume(response) == payload
        assert stream.closed and not harness.clients[0].is_closed
        assert harness.limiter.active == 0

    asyncio.run(scenario())


@pytest.mark.parametrize(
    "chunks",
    [
        [b"   \n", b"<html><body>secret</body></html>"],
        [b"\xef\xbb\xbf", b"  ", b'{"secret":"token"}'],
        [b"<", b'?xml version="1.0"?><Error>denied</Error>'],
        [b"<html>" + b"a" * (preview._PREVIEW_SNIFF_BYTES - 7) + "中".encode("utf-8") + b"</html>"],
    ],
)
def test_midstream_text_error_payloads_rejected_for_trickled_and_truncated_utf8(harness, chunks):
    payload = b"".join(chunks)
    start = 100
    end = start + len(payload) - 1

    class MultiChunkStream(TrackedStream):
        async def __aiter__(self):
            for chunk in chunks:
                yield chunk

    stream = MultiChunkStream()

    def handler(req):
        return httpx.Response(
            206,
            headers={
                "Content-Type": "application/octet-stream",
                "Content-Range": f"bytes {start}-{end}/{end + 100}",
                "Content-Length": str(len(payload)),
            },
            stream=stream,
        )

    harness.install(handler)
    item = harness.job()

    async def scenario():
        with pytest.raises(HTTPException) as raised:
            await preview.preview(request("GET", range_header=f"bytes={start}-{end}"), item.id)
        assert raised.value.status_code == 502
        assert stream.closed and not harness.clients[0].is_closed
        assert harness.limiter.active == 0

    asyncio.run(scenario())


def test_preview_head_then_get_reuses_one_connection_and_single_dns_lookup(harness, monkeypatch):
    import socket
    from httpcore._backends.mock import AsyncMockBackend, AsyncMockStream
    from app import network

    dns_calls = 0
    connections = 0
    connected_hosts: list[str] = []
    head_wire_response = (
        b"HTTP/1.1 206 Partial Content\r\nContent-Type: video/mp4\r\n"
        b"Content-Range: bytes 0-0/24\r\nContent-Length: 1\r\n\r\n" + MP4[:1]
    )
    get_wire_response = (
        b"HTTP/1.1 206 Partial Content\r\nContent-Type: video/mp4\r\n"
        b"Content-Range: bytes 0-23/24\r\nContent-Length: 24\r\n\r\n" + MP4
    )

    class WireBackend(AsyncMockBackend):
        async def connect_tcp(self, host, port, *args, **kwargs):
            nonlocal connections
            connections += 1
            connected_hosts.append(host)
            return AsyncMockStream([head_wire_response, get_wire_response, get_wire_response])

    def counted_getaddrinfo(host, port, type=0):
        nonlocal dns_calls
        dns_calls += 1
        return [(socket.AF_INET, socket.SOCK_STREAM, socket.IPPROTO_TCP, "", ("93.184.216.34", port))]

    def new_client(**kwargs):
        client = policy_async_client(**kwargs)
        client._transport._pool._network_backend._inner = WireBackend([])
        return client

    monkeypatch.setattr(network.socket, "getaddrinfo", counted_getaddrinfo)
    monkeypatch.setattr(preview, "policy_async_client", new_client)
    item = harness.job("http://media.test/video.mp4")

    async def scenario():
        try:
            head_resp = await preview.preview(request("HEAD"), item.id)
            assert head_resp.status_code == 200
            assert head_resp.headers["content-length"] == "24"
            assert "content-range" not in head_resp.headers

            get_resp1 = await preview.preview(request("GET", range_header="bytes=0-23"), item.id)
            assert await consume(get_resp1) == MP4

            get_resp2 = await preview.preview(request("GET", range_header="bytes=0-23"), item.id)
            assert await consume(get_resp2) == MP4

            assert connections == 1
            assert connected_hosts == ["93.184.216.34"]
            assert dns_calls == 1
            assert harness.limiter.active == 0
        finally:
            await preview.close_client()

    asyncio.run(scenario())


@pytest.mark.parametrize(
    "headers",
    [
        {"Content-Length": str(preview._HEAD_DRAIN_MAX_BYTES + 1)},
        {},
    ],
)
def test_head_oversized_or_unknown_length_200_skips_draining(harness, headers):
    class GuardedStream(httpx.AsyncByteStream):
        def __init__(self):
            self.iterated = False
            self.closed = False

        async def __aiter__(self):
            self.iterated = True
            yield b"should-not-be-read"

        async def aclose(self):
            self.closed = True

    stream = GuardedStream()
    harness.install(lambda req: httpx.Response(200, headers=headers, stream=stream))
    item = harness.job()

    async def scenario():
        response = await preview.preview(request("HEAD"), item.id)
        assert response.status_code == 200
        if "Content-Length" in headers:
            assert response.headers["content-length"] == headers["Content-Length"]
        else:
            assert "content-length" not in response.headers
        assert not stream.iterated
        assert stream.closed
        assert harness.limiter.active == 0

    asyncio.run(scenario())


@pytest.mark.parametrize("failure", ["timeout", "http_error"])
def test_head_drain_timeout_or_error_still_returns_head_response(harness, monkeypatch, failure):
    class FailingStream(httpx.AsyncByteStream):
        def __init__(self):
            self.closed = False

        async def __aiter__(self):
            if failure == "timeout":
                await asyncio.sleep(10)
            raise httpx.ReadError("synthetic head drain failure")
            yield b""  # pragma: no cover

        async def aclose(self):
            self.closed = True

    if failure == "timeout":
        monkeypatch.setattr(preview, "PREVIEW_TIMEOUT", 0.02)

    stream = FailingStream()
    harness.install(
        lambda req: httpx.Response(
            206,
            headers={"Content-Range": "bytes 0-0/1234", "Content-Length": "1"},
            stream=stream,
        )
    )
    item = harness.job()

    async def scenario():
        response = await preview.preview(request("HEAD"), item.id)
        assert response.status_code == 200
        assert response.headers["content-length"] == "1234"
        assert stream.closed
        assert harness.limiter.active == 0

    asyncio.run(scenario())
