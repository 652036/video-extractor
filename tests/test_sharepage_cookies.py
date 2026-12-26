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


def _install_async_httpx(monkeypatch, handler):
    from http.cookiejar import CookieJar
    from app.network import policy_async_client

    def _build(**kwargs):
        kwargs.setdefault("cookies", CookieJar(policy=sharepage._NoStoreCookiePolicy()))
        return policy_async_client(transport=httpx.MockTransport(handler), **kwargs)

    monkeypatch.setattr(sharepage, "policy_async_client", _build)


def test_async_ttwid_cache_single_flight_ttl_and_invalidation(monkeypatch, synthetic_cookies):
    import asyncio

    async def scenario():
        sharepage.clear_ttwid_cache()
        await sharepage.close_client()
        ttwid_calls = []
        share_calls = []
        token_seq = 0
        ttwid_gate = asyncio.Event()
        first_ttwid_started = asyncio.Event()

        async def handler(request: httpx.Request) -> httpx.Response:
            nonlocal token_seq
            url = str(request.url)
            cookies = _cookie_values(request.headers)
            if url == sharepage.TTWID_REGISTER_URL:
                assert cookies == {}
                token_seq += 1
                tok = f"guest-ttwid-{token_seq}"
                ttwid_calls.append(tok)
                if token_seq == 1:
                    first_ttwid_started.set()
                    await ttwid_gate.wait()
                return httpx.Response(
                    200,
                    json={"status_code": 0},
                    headers={"Set-Cookie": f"ttwid={tok}; Path=/; Secure; HttpOnly"},
                )
            if url == f"https://www.iesdouyin.com/share/video/{_DOUYIN_ID}/":
                share_calls.append(cookies.get("ttwid"))
                return httpx.Response(200, text=_DOUYIN_FULL_HTML)
            raise AssertionError(f"unexpected request: {url}")

        _install_async_httpx(monkeypatch, handler)
        engine = sharepage.SharePageEngine()
        target_url = f"https://www.douyin.com/video/{_DOUYIN_ID}"

        try:
            # 1. Single-flight: two concurrent cold parses share one anonymous ttwid POST.
            with cookie_scope(synthetic_cookies):
                t1 = asyncio.create_task(engine.extract_async(target_url))
                t2 = asyncio.create_task(engine.extract_async(target_url))
                await asyncio.wait_for(first_ttwid_started.wait(), timeout=2.0)
                ttwid_gate.set()
                r1, r2 = await asyncio.gather(t1, t2)
            assert r1["ok"] is True and r2["ok"] is True
            assert ttwid_calls == ["guest-ttwid-1"]
            assert share_calls == ["guest-ttwid-1", "guest-ttwid-1"]

            # 2. Warm parse reuses cached ttwid without another POST.
            with cookie_scope(synthetic_cookies):
                r3 = await engine.extract_async(target_url)
            assert r3["ok"] is True
            assert ttwid_calls == ["guest-ttwid-1"]
            assert share_calls == ["guest-ttwid-1", "guest-ttwid-1", "guest-ttwid-1"]

            # 3. TTL expiry triggers a fresh ttwid POST.
            sharepage._TTWID_CACHE_EXPIRES = 0.0
            with cookie_scope(CookieOpts()):
                r4 = await engine.extract_async(target_url)
            assert r4["ok"] is True
            assert ttwid_calls == ["guest-ttwid-1", "guest-ttwid-2"]
            assert share_calls[-1] == "guest-ttwid-2"
            assert len(sharepage._get_async_client().cookies.jar) == 0
        finally:
            sharepage.clear_ttwid_cache()
            await sharepage.close_client()

    asyncio.run(scenario())


def test_async_ttwid_invalidation_on_unhydrated_shell_and_replacement_cookie(monkeypatch):
    import asyncio

    async def scenario():
        sharepage.clear_ttwid_cache()
        await sharepage.close_client()
        ttwid_calls = 0
        share_seen = []

        async def handler(request: httpx.Request) -> httpx.Response:
            nonlocal ttwid_calls
            url = str(request.url)
            cookies = _cookie_values(request.headers)
            if url == sharepage.TTWID_REGISTER_URL:
                assert cookies == {}
                ttwid_calls += 1
                tok = f"fresh-ttwid-{ttwid_calls}"
                return httpx.Response(
                    200,
                    json={"status_code": 0},
                    headers={"Set-Cookie": f"ttwid={tok}; Path=/; Secure; HttpOnly"},
                )
            if url == f"https://www.iesdouyin.com/share/video/{_DOUYIN_ID}/":
                tok = cookies.get("ttwid")
                share_seen.append(tok)
                if tok == "stale-ttwid":
                    return httpx.Response(200, text=_DOUYIN_STUB_HTML)
                if tok == "fresh-ttwid-1":
                    # Return valid HTML AND a replacement Set-Cookie: ttwid=...
                    return httpx.Response(
                        200,
                        text=_DOUYIN_FULL_HTML,
                        headers={"Set-Cookie": "ttwid=replaced-ttwid; Domain=.iesdouyin.com; Path=/; HttpOnly"},
                    )
                return httpx.Response(200, text=_DOUYIN_FULL_HTML)
            return httpx.Response(200, text=_DOUYIN_STUB_HTML)

        _install_async_httpx(monkeypatch, handler)
        engine = sharepage.SharePageEngine()
        target_url = f"https://www.douyin.com/video/{_DOUYIN_ID}"
        try:
            # Seed stale cached ttwid: primary probe gets unhydrated shell, invalidates cache,
            # refreshes to fresh-ttwid-1, retries primary, and succeeds; the replacement Set-Cookie
            # also invalidates fresh-ttwid-1 so the next parse fetches fresh-ttwid-2.
            sharepage._set_cached_ttwid("stale-ttwid", ttl=600.0)
            with cookie_scope(CookieOpts()):
                res1 = await engine.extract_async(target_url)
            assert res1["ok"] is True
            assert share_seen == ["stale-ttwid", "fresh-ttwid-1"]
            assert ttwid_calls == 1
            assert sharepage._get_cached_ttwid() is None

            with cookie_scope(CookieOpts()):
                res2 = await engine.extract_async(target_url)
            assert res2["ok"] is True
            assert ttwid_calls == 2
            assert share_seen[-1] == "fresh-ttwid-2"
        finally:
            sharepage.clear_ttwid_cache()
            await sharepage.close_client()

    asyncio.run(scenario())


def test_async_loopback_connection_reuse_and_cached_ttwid(monkeypatch):
    import asyncio
    from http.cookiejar import CookieJar
    import httpx

    async def scenario():
        sharepage.clear_ttwid_cache()
        await sharepage.close_client()
        accepted_connections = 0
        ttwid_posts = 0
        share_gets = 0

        async def handle_client(reader: asyncio.StreamReader, writer: asyncio.StreamWriter):
            nonlocal accepted_connections, ttwid_posts, share_gets
            accepted_connections += 1
            try:
                while True:
                    head = await reader.readuntil(b"\r\n\r\n")
                    lines = head.decode("latin-1").split("\r\n")
                    method, path, _ = lines[0].split(" ", 2)
                    headers = {}
                    for line in lines[1:]:
                        if ":" in line:
                            k, v = line.split(":", 1)
                            headers[k.strip().lower()] = v.strip()
                    content_length = int(headers.get("content-length", "0"))
                    if content_length:
                        await reader.readexactly(content_length)
                    if method == "POST" and path == "/ttwid/union/register/":
                        ttwid_posts += 1
                        body = b'{"status_code":0}'
                        resp_head = (
                            "HTTP/1.1 200 OK\r\n"
                            "Content-Type: application/json\r\n"
                            "Set-Cookie: ttwid=loopback-ttwid-1; Path=/; HttpOnly\r\n"
                            f"Content-Length: {len(body)}\r\n"
                            "Connection: keep-alive\r\n\r\n"
                        ).encode("latin-1")
                        writer.write(resp_head + body)
                    else:
                        share_gets += 1
                        assert "ttwid=loopback-ttwid-1" in headers.get("cookie", "")
                        body = _DOUYIN_FULL_HTML.encode("utf-8")
                        resp_head = (
                            "HTTP/1.1 200 OK\r\n"
                            "Content-Type: text/html; charset=utf-8\r\n"
                            f"Content-Length: {len(body)}\r\n"
                            "Connection: keep-alive\r\n\r\n"
                        ).encode("latin-1")
                        writer.write(resp_head + body)
                    await writer.drain()
            except (asyncio.IncompleteReadError, ConnectionResetError, BrokenPipeError):
                pass
            finally:
                writer.close()

        server = await asyncio.start_server(handle_client, "127.0.0.1", 0)
        port = server.sockets[0].getsockname()[1]

        class _LoopbackRewriteTransport(httpx.AsyncHTTPTransport):
            async def handle_async_request(self, request: httpx.Request) -> httpx.Response:
                rewritten = request.url.copy_with(scheme="http", host="127.0.0.1", port=port)
                req = httpx.Request(
                    request.method,
                    rewritten,
                    headers=request.headers,
                    content=request.content,
                    extensions=request.extensions,
                )
                return await super().handle_async_request(req)

        # Allow non-secure ttwid cookie on our local HTTP loopback rewrite by scoping it without Secure
        orig_set = sharepage._set_scoped_ttwid

        def _set_loopback_ttwid(cookies, value, domain):
            orig_set(cookies, value, domain)
            for c in cookies.jar:
                if c.name == "ttwid":
                    c.secure = False

        monkeypatch.setattr(sharepage, "_set_scoped_ttwid", _set_loopback_ttwid)
        monkeypatch.setattr(
            sharepage,
            "policy_async_client",
            lambda **kwargs: httpx.AsyncClient(
                transport=_LoopbackRewriteTransport(limits=kwargs.get("limits")),
                follow_redirects=False,
                cookies=CookieJar(policy=sharepage._NoStoreCookiePolicy()),
                trust_env=False,
            ),
        )

        engine = sharepage.SharePageEngine()
        target_url = f"https://www.douyin.com/video/{_DOUYIN_ID}"
        try:
            async with server:
                try:
                    for _ in range(5):
                        with cookie_scope(CookieOpts()):
                            res = await engine.extract_async(target_url)
                        assert res["ok"] is True
                finally:
                    await sharepage.close_client()
        finally:
            sharepage.clear_ttwid_cache()
            await sharepage.close_client()

        assert ttwid_posts == 1
        assert share_gets == 5
        assert accepted_connections == 1

    asyncio.run(scenario())


def test_async_concurrent_cookie_isolation_on_shared_client(monkeypatch, tmp_path):
    import asyncio

    jar_a = tmp_path / "user-a.txt"
    jar_a.write_text(
        "# Netscape HTTP Cookie File\n"
        "share.test\tFALSE\t/private\tTRUE\t4102444800\twho\tuser-a\n"
        ".share.test\tTRUE\t/\tFALSE\t4102444800\tshared\ta-domain\n",
        encoding="utf-8",
    )
    jar_b = tmp_path / "user-b.txt"
    jar_b.write_text(
        "# Netscape HTTP Cookie File\n"
        "share.test\tFALSE\t/private\tTRUE\t4102444800\twho\tuser-b\n"
        ".share.test\tTRUE\t/\tFALSE\t4102444800\tshared\tb-domain\n",
        encoding="utf-8",
    )

    async def scenario():
        await sharepage.close_client()
        seen: dict[str, list[tuple[str, dict[str, str]]]] = {"a": [], "b": [], "anon": []}

        async def handler(request: httpx.Request) -> httpx.Response:
            tag = request.headers.get("x-test-user") or "anon"
            url = str(request.url)
            cookies = _cookie_values(request.headers)
            seen[tag].append((url, cookies))
            await asyncio.sleep(0.01)
            if url == "https://share.test/private/page":
                return httpx.Response(
                    302,
                    headers={
                        "Location": "https://share.test/public/page",
                        "Set-Cookie": f"ephemeral={tag}-resp; Path=/; Secure",
                    },
                )
            return httpx.Response(
                200,
                text=f"ok-{tag}",
                headers={"Set-Cookie": f"final={tag}-final; Path=/; Secure"},
            )

        _install_async_httpx(monkeypatch, handler)

        async def run_one(tag: str, opts: CookieOpts):
            with cookie_scope(opts):
                resp = await sharepage._fetch_async(
                    "https://share.test/private/page",
                    {"X-Test-User": tag, "Cookie": "override=forbidden"},
                )
            assert resp.status_code == 200
            return resp.text

        try:
            results = await asyncio.gather(
                run_one("a", CookieOpts(cookiefile=str(jar_a))),
                run_one("b", CookieOpts(cookiefile=str(jar_b))),
                run_one("anon", CookieOpts()),
            )
            assert results == ["ok-a", "ok-b", "ok-anon"]
            assert seen["a"] == [
                ("https://share.test/private/page", {"who": "user-a", "shared": "a-domain"}),
                ("https://share.test/public/page", {"shared": "a-domain", "ephemeral": "a-resp"}),
            ]
            assert seen["b"] == [
                ("https://share.test/private/page", {"who": "user-b", "shared": "b-domain"}),
                ("https://share.test/public/page", {"shared": "b-domain", "ephemeral": "b-resp"}),
            ]
            assert seen["anon"] == [
                ("https://share.test/private/page", {}),
                ("https://share.test/public/page", {"ephemeral": "anon-resp"}),
            ]
            # Shared client must never store any cookies.
            assert len(sharepage._get_async_client().cookies.jar) == 0
        finally:
            await sharepage.close_client()

    asyncio.run(scenario())


def test_async_concurrent_fallback_wave_cancels_stalled_probes_and_bounds_concurrency(monkeypatch):
    import asyncio
    import time

    async def scenario():
        sharepage.clear_ttwid_cache()
        await sharepage.close_client()
        stalled_cancelled = asyncio.Event()
        stalled_started = asyncio.Event()

        async def handler(request: httpx.Request) -> httpx.Response:
            url = str(request.url)
            if url == sharepage.TTWID_REGISTER_URL:
                return httpx.Response(
                    200,
                    json={"status_code": 0},
                    headers={"Set-Cookie": "ttwid=wave-ttwid; Path=/; Secure; HttpOnly"},
                )
            if url == f"https://www.iesdouyin.com/share/video/{_DOUYIN_ID}/":
                # Primary returns unhydrated shell
                return httpx.Response(200, text=_DOUYIN_STUB_HTML)
            if url == f"https://m.douyin.com/share/video/{_DOUYIN_ID}":
                # Earlier fallback candidate stalls for 5s
                stalled_started.set()
                try:
                    await asyncio.sleep(5.0)
                except asyncio.CancelledError:
                    stalled_cancelled.set()
                    raise
                return httpx.Response(200, text=_DOUYIN_STUB_HTML)
            if url == f"https://www.iesdouyin.com/share/note/{_DOUYIN_ID}":
                # Later fallback candidate succeeds quickly
                await asyncio.sleep(0.05)
                return httpx.Response(200, text=_DOUYIN_FULL_HTML)
            return httpx.Response(200, text=_DOUYIN_STUB_HTML)

        _install_async_httpx(monkeypatch, handler)
        engine = sharepage.SharePageEngine()
        try:
            start = time.monotonic()
            with cookie_scope(CookieOpts()):
                res = await engine.extract_async(f"https://www.douyin.com/video/{_DOUYIN_ID}")
            elapsed = time.monotonic() - start
            assert res["ok"] is True
            assert res["title"] == "谁杀了人？"
            assert elapsed < 1.5
            assert stalled_started.is_set()
            assert stalled_cancelled.is_set()

            # Verify _probe_wave_async caps concurrency at 4.
            in_flight = 0
            peak_in_flight = 0

            async def probe_dummy(page: str):
                nonlocal in_flight, peak_in_flight
                in_flight += 1
                peak_in_flight = max(peak_in_flight, in_flight)
                await asyncio.sleep(0.03)
                in_flight -= 1
                return ({"ok": True, "page": page} if page == "p7" else None), []

            winner, _ = await sharepage._probe_wave_async(
                [f"p{i}" for i in range(8)],
                probe_dummy,
                deadline=time.monotonic() + 5.0,
                max_concurrency=4,
            )
            assert winner == {"ok": True, "page": "p7"}
            assert peak_in_flight <= 4
        finally:
            sharepage.clear_ttwid_cache()
            await sharepage.close_client()

    asyncio.run(scenario())


def test_async_curl_fallback_reuses_single_session_and_pins_each_hop(monkeypatch, synthetic_cookies):
    import asyncio

    async def scenario():
        await sharepage.close_client()
        sessions_created = 0
        curl_calls = []

        class FakeAsyncCurlSession:
            def __init__(self, *, impersonate, trust_env, **kwargs):
                nonlocal sessions_created
                sessions_created += 1
                assert trust_env is False
                assert impersonate

            def __enter__(self):
                return self

            def __exit__(self, *args):
                pass

            def get(self, url, *, timeout, allow_redirects, headers, curl_options):
                assert allow_redirects is False
                assert curl_options and 10203 in curl_options
                curl_calls.append((url, _cookie_values(headers), curl_options[10203]))
                idx = CHAIN.index(url)
                if idx + 1 < len(CHAIN):
                    return SimpleNamespace(status_code=302, headers={"location": CHAIN[idx + 1]}, url=url, text="")
                return SimpleNamespace(status_code=200, headers={}, url=url, text="curl-ok")

        monkeypatch.setitem(sys.modules, "curl_cffi", SimpleNamespace(requests=SimpleNamespace(Session=FakeAsyncCurlSession)))
        monkeypatch.setitem(sys.modules, "curl_cffi.const", SimpleNamespace(CurlOpt=SimpleNamespace(RESOLVE=10203)))

        async def fail_httpx(request: httpx.Request) -> httpx.Response:
            raise httpx.ConnectError("synthetic httpx failure", request=request)

        _install_async_httpx(monkeypatch, fail_httpx)
        try:
            with cookie_scope(synthetic_cookies):
                resp = await sharepage._fetch_async(CHAIN[0], {"Cookie": "override=forbidden"})
            assert resp.status_code == 200
            assert resp.text == "curl-ok"
            assert sessions_created == 1
            assert [(u, c) for u, c, _ in curl_calls] == list(zip(CHAIN, EXPECTED_COOKIES))
            assert all(resolve_list for _, _, resolve_list in curl_calls)

            # BlockedUrlError on httpx must not fall back to curl_cffi.
            async def blocked_redirect(request: httpx.Request) -> httpx.Response:
                return httpx.Response(302, headers={"Location": "https://www.netflix.com/title/80057281"})

            _install_async_httpx(monkeypatch, blocked_redirect)
            await sharepage.close_client()
            prev_sessions = sessions_created
            with cookie_scope(synthetic_cookies), pytest.raises(BlockedUrlError, match="Netflix"):
                await sharepage._fetch_async(CHAIN[0], {})
            assert sessions_created == prev_sessions
        finally:
            await sharepage.close_client()

    asyncio.run(scenario())


def test_extract_run_engine_dispatches_sharepage_extract_async_natively(monkeypatch):
    import asyncio
    from app import extract, media_validation

    async def scenario():
        sharepage.clear_ttwid_cache()
        await sharepage.close_client()
        called_worker = False
        validated_async = False

        async def fail_worker(*args, **kwargs):
            nonlocal called_worker
            called_worker = True
            raise AssertionError("EXTRACT_PROCESS_WORK.run should not be used for SharePageEngine")

        async def fake_validate_async(result: dict) -> dict:
            nonlocal validated_async
            validated_async = True
            return {**result, "_media_checked": True}

        async def handler(request: httpx.Request) -> httpx.Response:
            url = str(request.url)
            if url == sharepage.TTWID_REGISTER_URL:
                return httpx.Response(
                    200,
                    json={"status_code": 0},
                    headers={"Set-Cookie": "ttwid=native-async; Path=/; Secure; HttpOnly"},
                )
            return httpx.Response(200, text=_DOUYIN_FULL_HTML)

        _install_async_httpx(monkeypatch, handler)
        monkeypatch.setattr(extract.EXTRACT_PROCESS_WORK, "run", fail_worker)
        monkeypatch.setattr(media_validation, "validate_result_async", fake_validate_async)

        try:
            with cookie_scope(CookieOpts()):
                res = await extract._run_engine(
                    sharepage.SharePageEngine(),
                    f"https://www.douyin.com/video/{_DOUYIN_ID}",
                    timeout=5.0,
                )
            assert res["ok"] is True
            assert res["_media_checked"] is True
            assert called_worker is False
            assert validated_async is True
        finally:
            sharepage.clear_ttwid_cache()
            await sharepage.close_client()

    asyncio.run(scenario())


def test_async_kuaishou_concurrent_fallback_wave_cancels_stalled_probes(monkeypatch):
    import asyncio
    import time

    ks_id = "3xtestphoto99"
    ks_full_html = (
        '<html><script>window.INIT_STATE = {"photo":{"photoId":"3xtestphoto99",'
        '"caption":"快手测试","mainMvUrls":[{"url":"https://txmov2.a.kwimgs.com/upic/test.mp4"}]}};</script></html>'
    )

    async def scenario():
        await sharepage.close_client()
        stalled_started = asyncio.Event()
        stalled_cancelled = asyncio.Event()

        async def handler(request: httpx.Request) -> httpx.Response:
            url = str(request.url)
            if url == f"https://v.m.chenzhongtech.com/fw/photo/{ks_id}":
                return httpx.Response(200, text="<html>empty</html>")
            if url == f"https://m.gifshow.com/fw/photo/{ks_id}":
                stalled_started.set()
                try:
                    await asyncio.sleep(5.0)
                except asyncio.CancelledError:
                    stalled_cancelled.set()
                    raise
                return httpx.Response(200, text="<html>empty</html>")
            if url == f"https://www.kuaishou.com/short-video/{ks_id}":
                await asyncio.sleep(0.05)
                return httpx.Response(200, text=ks_full_html)
            return httpx.Response(200, text="<html>empty</html>")

        _install_async_httpx(monkeypatch, handler)
        engine = sharepage.SharePageEngine()
        try:
            start = time.monotonic()
            with cookie_scope(CookieOpts()):
                res = await engine.extract_async(f"https://www.kuaishou.com/short-video/{ks_id}")
            elapsed = time.monotonic() - start
            assert res["ok"] is True
            assert res["title"] == "快手测试"
            assert res["direct_url"] == "https://txmov2.a.kwimgs.com/upic/test.mp4"
            assert elapsed < 1.5
            assert stalled_started.is_set()
            assert stalled_cancelled.is_set()
        finally:
            await sharepage.close_client()

    asyncio.run(scenario())



