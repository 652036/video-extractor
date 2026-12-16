"""Offline regression tests restricting local cookie paths and browser cookies to loopback clients."""

from __future__ import annotations

import asyncio
from pathlib import Path
from types import SimpleNamespace

import httpx
import pytest

from app import cookies as cookies_mod
from app import main
from app.cookies import CookieOpts, current
from app.jobs import JobStore
from app.main import _REMOTE_LOCAL_COOKIE_ERROR, _is_loopback_client, app

VALID_NETSCAPE = (
    "# Netscape HTTP Cookie File\n"
    ".example.com\tTRUE\t/\tFALSE\t0\tinert_key\tinert_val\n"
)


def _stub_parse_dependencies(monkeypatch, tmp_path: Path):
    """Stub extract_media and JobStore so /api/parse stays 100% offline."""
    store = JobStore(download_dir=tmp_path / "dl", cookie_upload_dir=tmp_path / "cookies")
    monkeypatch.setattr(main, "STORE", store)
    monkeypatch.setattr(cookies_mod, "COOKIE_UPLOAD_DIR", tmp_path / "cookies")

    seen_opts: list[CookieOpts] = []

    async def fake_extract_media(url: str):
        seen_opts.append(current())
        return {
            "ok": True,
            "page_url": url,
            "title": "Sample Video",
            "ext": "mp4",
            "filesize": 1024,
            "thumbnail": None,
            "extractor": "stub",
            "platform": "example.com",
            "direct_url": "https://cdn.example.com/video.mp4",
            "needs_merge": False,
            "preview_available": False,
            "_url_policy_checked": True,
        }

    monkeypatch.setattr(main, "extract_media", fake_extract_media)
    return seen_opts


def test_is_loopback_client_checks_direct_ip_and_fails_closed():
    def make_req(client, headers=None):
        return SimpleNamespace(client=client, headers=headers or {})

    assert _is_loopback_client(make_req(SimpleNamespace(host="127.0.0.1"))) is True
    assert _is_loopback_client(make_req(SimpleNamespace(host="127.0.0.2"))) is True
    assert _is_loopback_client(make_req(SimpleNamespace(host="::1"))) is True
    assert _is_loopback_client(make_req(SimpleNamespace(host="::ffff:127.0.0.1"))) is True
    assert _is_loopback_client(make_req(SimpleNamespace(host="::ffff:7f00:1"))) is True

    # Non-loopback, IPv4-mapped non-loopback, missing, and unparseable values fail closed.
    assert _is_loopback_client(make_req(SimpleNamespace(host="203.0.113.42"))) is False
    assert _is_loopback_client(make_req(SimpleNamespace(host="192.0.2.10"))) is False
    assert _is_loopback_client(make_req(SimpleNamespace(host="::ffff:203.0.113.42"))) is False
    assert _is_loopback_client(make_req(SimpleNamespace(host="0.0.0.0"))) is False
    assert _is_loopback_client(make_req(SimpleNamespace(host="::"))) is False
    assert _is_loopback_client(make_req(SimpleNamespace(host="testclient"))) is False
    assert _is_loopback_client(make_req(SimpleNamespace(host="localhost"))) is False
    assert _is_loopback_client(make_req(SimpleNamespace(host="not-an-ip"))) is False
    assert _is_loopback_client(make_req(SimpleNamespace(host=""))) is False
    assert _is_loopback_client(make_req(None)) is False

    # Never trusts X-Forwarded-For or Host headers.
    spoofed = make_req(
        SimpleNamespace(host="203.0.113.42"),
        headers={"x-forwarded-for": "127.0.0.1", "host": "127.0.0.1:8787"},
    )
    assert _is_loopback_client(spoofed) is False


def test_forwarded_requests_and_proxy_opt_out_disallow_local_options(monkeypatch):
    local = SimpleNamespace(host="127.0.0.1")
    for name in ("forwarded", "x-forwarded-for", "x-real-ip", "x-forwarded-host", "x-forwarded-proto"):
        assert not _is_loopback_client(SimpleNamespace(client=local, headers={name: "test"}))
    monkeypatch.setenv("VIDEO_EXTRACTOR_DISABLE_LOCAL_COOKIE_OPTIONS", "1")
    assert not _is_loopback_client(SimpleNamespace(client=local, headers={}))


def test_remote_parse_rejects_local_cookie_options_uniformly_before_lookup(monkeypatch, tmp_path):
    monkeypatch.setenv("VIDEO_EXTRACTOR_HOST", "192.0.2.10")
    _stub_parse_dependencies(monkeypatch, tmp_path)

    missing_path = tmp_path / "does-not-exist.txt"
    json_path = tmp_path / "inert.json"
    json_path.write_text('{"inert": true}', encoding="utf-8")
    valid_path = tmp_path / "valid_cookies.txt"
    valid_path.write_text(VALID_NETSCAPE, encoding="utf-8")

    def forbidden_resolve(_path):
        raise AssertionError("resolve_local_path must not be called for remote clients")

    def forbidden_validate(_browser):
        raise AssertionError("validate_browser must not be called for remote clients")

    monkeypatch.setattr(main, "resolve_local_path", forbidden_resolve)
    monkeypatch.setattr(main, "validate_browser", forbidden_validate)

    headers = {
        "Host": "192.0.2.10:8787",
        "Origin": "http://192.0.2.10:8787",
        "X-Forwarded-For": "127.0.0.1",
    }

    payloads = [
        {"url": "https://example.com/video/1", "cookies_path": str(missing_path)},
        {"url": "https://example.com/video/1", "cookies_path": str(json_path)},
        {"url": "https://example.com/video/1", "cookies_path": str(valid_path)},
        {"url": "https://example.com/video/1", "cookies_from_browser": "chrome"},
        {"url": "https://example.com/video/1", "cookies_from_browser": "notabrowser"},
    ]

    async def run():
        transport = httpx.ASGITransport(app=app, client=("203.0.113.42", 54321))
        async with httpx.AsyncClient(transport=transport, base_url="http://192.0.2.10:8787") as client:
            responses = []
            for payload in payloads:
                resp = await client.post("/api/parse", json=payload, headers=headers)
                responses.append(resp)
            return responses

    responses = asyncio.run(run())
    bodies = []
    for resp in responses:
        assert resp.status_code == 403
        body = resp.json()
        assert body["ok"] is False
        assert body["error"] == _REMOTE_LOCAL_COOKIE_ERROR
        bodies.append(body)

    # All remote rejections must produce identical payloads (no path/format oracle).
    assert all(body == bodies[0] for body in bodies)


def test_remote_ipv4_mapped_and_spoofed_loopback_host_still_rejected(monkeypatch, tmp_path):
    monkeypatch.setenv("VIDEO_EXTRACTOR_HOST", "192.0.2.10")
    _stub_parse_dependencies(monkeypatch, tmp_path)

    async def run():
        results = []
        for client_addr in (("203.0.113.42", 54321), ("::ffff:203.0.113.42", 54321)):
            transport = httpx.ASGITransport(app=app, client=client_addr)
            async with httpx.AsyncClient(transport=transport, base_url="http://127.0.0.1:8787") as client:
                resp = await client.post(
                    "/api/parse",
                    json={"url": "https://example.com/video/1", "cookies_from_browser": "chrome"},
                    headers={
                        "Host": "127.0.0.1:8787",
                        "Origin": "http://127.0.0.1:8787",
                        "X-Forwarded-For": "127.0.0.1",
                    },
                )
                results.append(resp)
        return results

    for resp in asyncio.run(run()):
        assert resp.status_code == 403
        assert resp.json()["ok"] is False
        assert resp.json()["error"] == _REMOTE_LOCAL_COOKIE_ERROR


def test_missing_asgi_client_fails_closed_with_403(monkeypatch, tmp_path):
    _stub_parse_dependencies(monkeypatch, tmp_path)

    async def run():
        body = b'{"url":"https://example.com/video/1","cookies_path":"/etc/hosts"}'
        sent = []

        async def receive():
            return {"type": "http.request", "body": body, "more_body": False}

        async def send(message):
            sent.append(message)

        scope = {
            "type": "http",
            "asgi": {"version": "3.0"},
            "http_version": "1.1",
            "method": "POST",
            "scheme": "http",
            "path": "/api/parse",
            "raw_path": b"/api/parse",
            "query_string": b"",
            "headers": [
                (b"host", b"127.0.0.1:8787"),
                (b"content-type", b"application/json"),
                (b"content-length", str(len(body)).encode("ascii")),
            ],
            "client": None,
            "server": ("127.0.0.1", 8787),
        }
        await app(scope, receive, send)
        return sent

    messages = asyncio.run(run())
    start = next(m for m in messages if m["type"] == "http.response.start")
    assert start["status"] == 403


def test_remote_multipart_cookies_file_upload_succeeds_and_local_fields_rejected(monkeypatch, tmp_path):
    monkeypatch.setenv("VIDEO_EXTRACTOR_HOST", "192.0.2.10")
    seen_opts = _stub_parse_dependencies(monkeypatch, tmp_path)
    upload_dir = tmp_path / "cookies"
    headers = {"Host": "192.0.2.10:8787", "Origin": "http://192.0.2.10:8787"}

    async def run():
        transport = httpx.ASGITransport(app=app, client=("203.0.113.42", 54321))
        async with httpx.AsyncClient(transport=transport, base_url="http://192.0.2.10:8787") as client:
            ok_resp = await client.post(
                "/api/parse",
                data={"url": "https://example.com/video/1"},
                files={"cookies_file": ("cookies.txt", VALID_NETSCAPE.encode("utf-8"), "text/plain")},
                headers=headers,
            )
            before_files = set(upload_dir.glob("c_*.txt")) if upload_dir.exists() else set()
            rejected_resp = await client.post(
                "/api/parse",
                data={"url": "https://example.com/video/1", "cookies_path": "/tmp/any.txt"},
                files={"cookies_file": ("cookies.txt", VALID_NETSCAPE.encode("utf-8"), "text/plain")},
                headers=headers,
            )
            after_files = set(upload_dir.glob("c_*.txt")) if upload_dir.exists() else set()
            return ok_resp, rejected_resp, before_files, after_files

    ok_resp, rejected_resp, before_files, after_files = asyncio.run(run())
    assert ok_resp.status_code == 200
    assert ok_resp.json()["ok"] is True
    assert len(seen_opts) == 1
    assert seen_opts[0].cookiefile is not None
    assert Path(seen_opts[0].cookiefile).parent == upload_dir

    assert rejected_resp.status_code == 403
    assert rejected_resp.json()["ok"] is False
    assert rejected_resp.json()["error"] == _REMOTE_LOCAL_COOKIE_ERROR
    # Uploaded temp file from the rejected multipart request must be cleaned up.
    assert after_files == before_files


def test_remote_parse_still_uses_operator_env_cookie_defaults(monkeypatch, tmp_path):
    monkeypatch.setenv("VIDEO_EXTRACTOR_HOST", "192.0.2.10")
    seen_opts = _stub_parse_dependencies(monkeypatch, tmp_path)
    env_cookie = tmp_path / "env_cookies.txt"
    env_cookie.write_text(VALID_NETSCAPE, encoding="utf-8")
    monkeypatch.setattr(cookies_mod, "COOKIES_FILE", str(env_cookie))
    monkeypatch.setattr(cookies_mod, "COOKIES_FROM_BROWSER", "chrome")

    headers = {"Host": "192.0.2.10:8787", "Origin": "http://192.0.2.10:8787"}

    async def run():
        transport = httpx.ASGITransport(app=app, client=("203.0.113.42", 54321))
        async with httpx.AsyncClient(transport=transport, base_url="http://192.0.2.10:8787") as client:
            return await client.post(
                "/api/parse",
                json={"url": "https://example.com/video/1"},
                headers=headers,
            )

    resp = asyncio.run(run())
    assert resp.status_code == 200
    assert resp.json()["ok"] is True
    assert len(seen_opts) == 1
    assert seen_opts[0].cookiefile == str(env_cookie)
    assert seen_opts[0].cookies_from_browser == "chrome"


@pytest.mark.parametrize("client_ip", ["127.0.0.1", "::1", "::ffff:127.0.0.1"])
def test_loopback_clients_can_use_local_cookies_path_and_browser(monkeypatch, tmp_path, client_ip):
    seen_opts = _stub_parse_dependencies(monkeypatch, tmp_path)
    valid_path = tmp_path / "local_cookies.txt"
    valid_path.write_text(VALID_NETSCAPE, encoding="utf-8")

    headers = {"Host": "127.0.0.1:8787", "Origin": "http://127.0.0.1:8787"}

    async def run():
        transport = httpx.ASGITransport(app=app, client=(client_ip, 54321))
        async with httpx.AsyncClient(transport=transport, base_url="http://127.0.0.1:8787") as client:
            r_path = await client.post(
                "/api/parse",
                json={"url": "https://example.com/video/1", "cookies_path": str(valid_path)},
                headers=headers,
            )
            r_browser = await client.post(
                "/api/parse",
                json={"url": "https://example.com/video/2", "cookies_from_browser": "chrome"},
                headers=headers,
            )
            return r_path, r_browser

    r_path, r_browser = asyncio.run(run())
    assert r_path.status_code == 200
    assert r_path.json()["ok"] is True
    assert r_browser.status_code == 200
    assert r_browser.json()["ok"] is True
    assert seen_opts[0].cookiefile == str(valid_path.resolve())
    assert seen_opts[1].cookies_from_browser == "chrome"
