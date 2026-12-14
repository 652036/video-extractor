"""Offline regression tests for the pure-ASGI security headers middleware."""

from __future__ import annotations

import asyncio

from fastapi.testclient import TestClient

from app import main
from app.jobs import JobStore
from app.main import _DOCS_CSP, _STRICT_CSP, _SecurityHeadersMiddleware, app
from app.resources import CapacityLimiter, SlidingWindowRateLimiter


EXPECTED_STRICT_CSP = _STRICT_CSP.decode("ascii")
EXPECTED_DOCS_CSP = _DOCS_CSP.decode("ascii")


def _assert_default_security_headers(headers) -> None:
    assert headers.get("x-content-type-options") == "nosniff"
    assert headers.get("x-frame-options") == "DENY"
    assert headers.get("referrer-policy") == "no-referrer"
    assert "strict-transport-security" not in headers
    assert len(headers.get_list("x-content-type-options")) == 1
    assert len(headers.get_list("x-frame-options")) == 1
    assert len(headers.get_list("referrer-policy")) == 1


def test_index_static_and_health_security_headers():
    with TestClient(app) as client:
        for path in ("/", "/static/app.js", "/api/health"):
            resp = client.get(path)
            assert resp.status_code == 200, f"unexpected status for {path}: {resp.status_code}"
            _assert_default_security_headers(resp.headers)
            csp = resp.headers.get("content-security-policy")
            assert csp == EXPECTED_STRICT_CSP
            assert "frame-ancestors 'none'" in csp
            assert "img-src 'self' https: data:" in csp
            assert "media-src 'self' blob:" in csp


def test_download_streaming_and_error_security_headers(monkeypatch, tmp_path):
    store = JobStore(download_dir=tmp_path, cookie_upload_dir=tmp_path)
    payload = b"\x00\x00\x00\x18ftypmp42" + b"a" * 4096
    video_path = tmp_path / "sample.mp4"
    video_path.write_bytes(payload)
    item = store.create(
        page_url="https://www.douyin.com/video/7321000000000000001",
        title="Security Header Test",
        ext="mp4",
        filesize=len(payload),
        thumbnail=None,
        extractor="share-page",
        platform="Douyin",
        direct_url=None,
        extra={},
    )
    store.set_path(item.id, video_path)

    async def fake_run(fn, /, job_item, **kwargs):
        return job_item.filepath

    monkeypatch.setattr(main, "STORE", store)
    monkeypatch.setattr(main, "DOWNLOAD_TRANSFER_ADMISSION", CapacityLimiter(4))
    monkeypatch.setattr(main, "DOWNLOAD_RATE", SlidingWindowRateLimiter(1000))
    monkeypatch.setattr(main.DOWNLOAD_PROCESS_WORK, "run", fake_run)

    with TestClient(app) as client:
        ok_resp = client.get(f"/api/download?job={item.id}")
        assert ok_resp.status_code == 200
        assert ok_resp.content == payload
        _assert_default_security_headers(ok_resp.headers)
        assert ok_resp.headers.get("content-security-policy") == EXPECTED_STRICT_CSP

        missing_resp = client.get("/api/download?job=missing_job_id")
        assert missing_resp.status_code == 404
        _assert_default_security_headers(missing_resp.headers)
        assert missing_resp.headers.get("content-security-policy") == EXPECTED_STRICT_CSP


def test_docs_routes_exempt_from_strict_script_style_csp():
    with TestClient(app) as client:
        for path in ("/api/docs", "/docs/oauth2-redirect"):
            resp = client.get(path)
            assert resp.status_code == 200
            _assert_default_security_headers(resp.headers)
            csp = resp.headers.get("content-security-policy")
            assert csp == EXPECTED_DOCS_CSP
            assert "script-src" not in csp
            assert "style-src" not in csp

        compat_resp = client.get("/api/docs/oauth2-redirect")
        _assert_default_security_headers(compat_resp.headers)
        assert compat_resp.headers.get("content-security-policy") == EXPECTED_DOCS_CSP


def test_host_and_cross_origin_checks_remain_enforced_with_security_headers():
    with TestClient(app, base_url="http://127.0.0.1:8787") as client:
        bad_host = client.get(
            "/api/health",
            headers={"Host": "rebind-canary.example:8787"},
        )
        assert bad_host.status_code == 400
        _assert_default_security_headers(bad_host.headers)

        cross_site = client.get(
            "/api/download?job=12345678",
            headers={"Host": "127.0.0.1:8787", "Sec-Fetch-Site": "cross-site"},
        )
        assert cross_site.status_code == 403
        _assert_default_security_headers(cross_site.headers)


def test_middleware_preserves_route_specific_headers_case_insensitively():
    async def custom_app(scope, receive, send):
        await send(
            {
                "type": "http.response.start",
                "status": 200,
                "headers": [
                    (b"X-Content-Type-Options", b"nosniff"),
                    (b"X-Frame-Options", b"SAMEORIGIN"),
                    (b"Referrer-Policy", b"strict-origin"),
                    (b"Content-Security-Policy", b"default-src 'none'"),
                ],
            }
        )
        await send({"type": "http.response.body", "body": b"ok", "more_body": False})

    wrapped = _SecurityHeadersMiddleware(custom_app)
    sent = []

    async def run():
        async def receive():
            return {"type": "http.request", "body": b"", "more_body": False}

        async def send(message):
            sent.append(message)

        scope = {"type": "http", "method": "GET", "path": "/custom", "headers": []}
        await wrapped(scope, receive, send)

    asyncio.run(run())
    start_headers = sent[0]["headers"]
    by_lower = {}
    for name, value in start_headers:
        by_lower.setdefault(name.lower(), []).append(value)

    assert by_lower[b"x-content-type-options"] == [b"nosniff"]
    assert by_lower[b"x-frame-options"] == [b"SAMEORIGIN"]
    assert by_lower[b"referrer-policy"] == [b"strict-origin"]
    assert by_lower[b"content-security-policy"] == [b"default-src 'none'"]


def test_middleware_streams_chunks_without_buffering_and_passes_non_http():
    events = []
    release_second_chunk = asyncio.Event()

    async def streaming_app(scope, receive, send):
        if scope["type"] != "http":
            events.append(("passthrough", scope["type"]))
            return
        await send({"type": "http.response.start", "status": 200, "headers": []})
        await send({"type": "http.response.body", "body": b"chunk-1", "more_body": True})
        await release_second_chunk.wait()
        await send({"type": "http.response.body", "body": b"chunk-2", "more_body": False})

    wrapped = _SecurityHeadersMiddleware(streaming_app)

    async def run():
        async def receive():
            return {"type": "http.request", "body": b"", "more_body": False}

        async def send(message):
            if message["type"] == "http.response.body":
                events.append(("body", message["body"]))
                if message["body"] == b"chunk-1":
                    # Proves chunk-1 reached the client before chunk-2 was even produced.
                    release_second_chunk.set()

        await wrapped({"type": "lifespan"}, receive, send)
        await wrapped({"type": "websocket", "path": "/ws"}, receive, send)
        await wrapped({"type": "http", "method": "GET", "path": "/stream"}, receive, send)

    asyncio.run(run())
    assert events == [
        ("passthrough", "lifespan"),
        ("passthrough", "websocket"),
        ("body", b"chunk-1"),
        ("body", b"chunk-2"),
    ]
