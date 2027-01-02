"""Unit and endpoint tests verifying redaction across errors and server logs."""

from __future__ import annotations

import asyncio
import logging
from pathlib import Path
from types import SimpleNamespace

import httpx
import pytest
from fastapi.testclient import TestClient

from app import cookies as cookies_mod
from app import extract as extract_mod
from app import main as main_mod
from app.download import DownloadLimitExceeded, DownloadTimedOut
from app.engines import douyin_browser, sharepage, webparser
from app.redaction import REDACTED, REDACTED_PATH, redact_exception, redact_text, redact_url
from app.resources import ProcessWork


CANARY_TOKEN = "CANARY_SECRET_TOKEN_7391"
CANARY_COOKIE_PATH = "/tmp/nonexistent_canary_cookies_9482.txt"


def test_redact_url_strips_query_fragment_and_userinfo():
    raw = f"https://alice:s3cr3t@www.kuaishou.com:8443/profile/demo?token={CANARY_TOKEN}&a=1#frag"
    assert redact_url(raw) == "https://www.kuaishou.com:8443/profile/demo"

    assert redact_url(f"https://www.douyin.com/video/123?sig={CANARY_TOKEN}") == "https://www.douyin.com/video/123"
    assert redact_url(f"http://user:pass@[::1]:8080/watch?k={CANARY_TOKEN}#top") == "http://[::1]:8080/watch"
    assert redact_url("") == ""
    assert redact_url(None) == ""


def test_redact_text_strips_urls_secrets_and_local_paths():
    sample = (
        f"GET 'https://bob:pw@www.kuaishou.com/profile/demo?token={CANARY_TOKEN}#sec' failed; "
        f"Authorization: Bearer tok_12345; Cookie: sid=secretval; "
        f"access_token=abc123; path={CANARY_COOKIE_PATH}; "
        f"home=~/private/cookies.txt; win=C:\\Users\\alice\\cookies.txt"
    )
    redacted = redact_text(sample)

    assert CANARY_TOKEN not in redacted
    assert "bob:pw" not in redacted
    assert "tok_12345" not in redacted
    assert "secretval" not in redacted
    assert "abc123" not in redacted
    assert CANARY_COOKIE_PATH not in redacted
    assert "private/cookies.txt" not in redacted
    assert "Users\\alice\\cookies.txt" not in redacted
    assert "https://www.kuaishou.com/profile/demo" in redacted
    assert REDACTED in redacted
    assert REDACTED_PATH in redacted

    # Ensure normal Chinese UI/error categories and slash labels are preserved
    assert redact_text("不支持会员/DRM 平台：Netflix") == "不支持会员/DRM 平台：Netflix"
    assert redact_text("webparser/17change: HTTP 502") == "webparser/17change: HTTP 502"


def test_redact_exception_returns_type_name_only():
    exc = RuntimeError(f"failed reading {CANARY_COOKIE_PATH} for https://x.test/?token={CANARY_TOKEN}")
    assert redact_exception(exc) == "RuntimeError"


def _worker_raise_sensitive():
    raise RuntimeError(f"boom at {CANARY_COOKIE_PATH} https://example.com/v?token={CANARY_TOKEN}")


def test_process_work_redacts_worker_exception():
    worker = ProcessWork(1)
    with pytest.raises(RuntimeError) as exc_info:
        asyncio.run(worker.run(_worker_raise_sensitive, timeout=10))
    msg = str(exc_info.value)
    assert msg.startswith("RuntimeError:")
    assert CANARY_TOKEN not in msg
    assert CANARY_COOKIE_PATH not in msg
    assert "https://example.com/v" in msg
    assert REDACTED_PATH in msg


def test_sharepage_errors_strip_query_tokens_userinfo_and_raw_exceptions(monkeypatch):
    def failing_fetch(url, headers, timeout, client):
        raise httpx.ConnectError(f"proxy refused for {url} using {CANARY_COOKIE_PATH}")

    monkeypatch.setattr(sharepage, "_fetch", failing_fetch)
    monkeypatch.setattr(sharepage, "expand_share_url", lambda u: u)
    monkeypatch.setattr(sharepage, "_ensure_douyin_ttwid", lambda *a, **k: None)

    ks_url = f"https://user:pass@www.kuaishou.com/profile/demo?token={CANARY_TOKEN}#frag"
    ks_res = sharepage._extract_kuaishou(ks_url)
    assert ks_res["ok"] is False
    assert CANARY_TOKEN not in ks_res["error"]
    assert "user:pass" not in ks_res["error"]
    assert CANARY_COOKIE_PATH not in ks_res["error"]
    assert "https://www.kuaishou.com/profile/demo" in ks_res["error"]
    assert "ConnectError" in ks_res["error"]

    dy_url = f"https://user:pass@www.douyin.com/share/demo?token={CANARY_TOKEN}"
    dy_res = sharepage._extract_douyin(dy_url)
    assert dy_res["ok"] is False
    assert CANARY_TOKEN not in dy_res["error"]
    assert "user:pass" not in dy_res["error"]
    assert CANARY_COOKIE_PATH not in dy_res["error"]
    assert "ConnectError" in dy_res["error"]


def test_parse_endpoint_redacts_query_tokens_and_cookie_path_in_response_and_logs(monkeypatch, caplog):
    monkeypatch.setattr(cookies_mod, "COOKIES_FILE", CANARY_COOKIE_PATH)

    class FailingShareEngine:
        name = "share-page"
        stage = 10

        def available(self) -> bool:
            return True

        def matches(self, url: str) -> bool:
            return True

        def extract(self, url: str) -> dict:
            return {
                "ok": False,
                "error": f"{url}: failed with {CANARY_COOKIE_PATH}",
            }

    class RaisingEngine:
        name = "yt-dlp"
        stage = 20

        def available(self) -> bool:
            return True

        def matches(self, url: str) -> bool:
            return True

        def extract(self, url: str) -> dict:
            raise RuntimeError(f"raw exception {url} {CANARY_COOKIE_PATH}")

    monkeypatch.setattr(extract_mod, "get_engines", lambda: [FailingShareEngine(), RaisingEngine()])

    async def failing_expand(url: str) -> str:
        raise RuntimeError(f"expand fail {url}")

    async def inline_run(engine, url: str, _timeout: float) -> dict:
        return engine.extract(url)

    monkeypatch.setattr(extract_mod, "_expand_share", failing_expand)
    monkeypatch.setattr(extract_mod, "_run_engine", inline_run)

    caplog.set_level(logging.INFO, logger="video_extractor")
    with TestClient(main_mod.app) as client:
        health = client.get("/api/health")
        assert health.status_code == 200
        assert health.json()["ok"] is True
        assert health.json()["cookies"]["file_configured"] is False

        resp = client.post(
            "/api/parse",
            json={"url": f"https://www.kuaishou.com/profile/demo?token={CANARY_TOKEN}"},
        )
        assert resp.status_code == 200
        body = resp.json()
        assert body["ok"] is False
        assert CANARY_TOKEN not in body["error"]
        assert CANARY_COOKIE_PATH not in body["error"]
        assert "https://www.kuaishou.com/profile/demo" in body["error"]

    logs = caplog.text
    assert CANARY_COOKIE_PATH not in logs
    assert CANARY_TOKEN not in logs
    assert "VIDEO_EXTRACTOR_COOKIES path missing or unreadable" in logs


def test_cookies_from_browser_skip_logs_only_exception_type(monkeypatch, caplog):
    import yt_dlp.cookies as yt_cookies

    def boom(*_args, **_kwargs):
        raise OSError(f"cannot open {CANARY_COOKIE_PATH} secret={CANARY_TOKEN}")

    monkeypatch.setattr(yt_cookies, "extract_cookies_from_browser", boom)
    caplog.set_level(logging.INFO, logger="video_extractor")

    out = cookies_mod.cookies_for_domains(
        ("goofish.com",),
        cookies_mod.CookieOpts(cookies_from_browser="chrome"),
    )
    assert out == []
    assert "cookies_from_browser extract skip: OSError" in caplog.text
    assert CANARY_COOKIE_PATH not in caplog.text
    assert CANARY_TOKEN not in caplog.text


def test_download_endpoint_returns_generic_502_and_preserves_limit_and_timeout(monkeypatch, caplog):
    job = main_mod.STORE.create(
        page_url=f"https://www.douyin.com/video/123?token={CANARY_TOKEN}",
        title="demo",
        ext="mp4",
        filesize=None,
        thumbnail=None,
        extractor="yt-dlp",
        platform="抖音",
        direct_url=None,
    )

    async def fail_generic(*_args, **_kwargs):
        raise RuntimeError(f"OSError: cannot open {CANARY_COOKIE_PATH} for ?token={CANARY_TOKEN}")

    monkeypatch.setattr(main_mod.DOWNLOAD_PROCESS_WORK, "run", fail_generic)
    caplog.set_level(logging.WARNING, logger="video_extractor")

    with TestClient(main_mod.app) as client:
        r = client.get(f"/api/download?job={job.id}")
        assert r.status_code == 502
        assert r.json()["detail"] == "下载失败"
        assert CANARY_COOKIE_PATH not in r.text
        assert CANARY_TOKEN not in r.text

        async def fail_limit(*_args, **_kwargs):
            raise DownloadLimitExceeded("文件过大")

        monkeypatch.setattr(main_mod.DOWNLOAD_PROCESS_WORK, "run", fail_limit)
        r_limit = client.get(f"/api/download?job={job.id}")
        assert r_limit.status_code == 502
        assert "文件过大" in r_limit.json()["detail"]

        async def fail_timeout(*_args, **_kwargs):
            raise DownloadTimedOut("下载超时")

        monkeypatch.setattr(main_mod.DOWNLOAD_PROCESS_WORK, "run", fail_timeout)
        r_timeout = client.get(f"/api/download?job={job.id}")
        assert r_timeout.status_code == 504
        assert r_timeout.json()["detail"] == "下载超时"

    assert CANARY_COOKIE_PATH not in caplog.text
    assert CANARY_TOKEN not in caplog.text
    assert "error_type=RuntimeError" in caplog.text


def test_webparser_logs_status_only_without_upstream_body_or_raw_exception(monkeypatch, caplog):
    secret_body = f'{{"code": 500, "msg": "upstream secret {CANARY_TOKEN} at {CANARY_COOKIE_PATH}"}}'

    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, text=secret_body, headers={"content-type": "application/json"})

    def fake_client(**kwargs):
        kwargs.pop("follow_redirects", None)
        return httpx.Client(transport=httpx.MockTransport(handler), follow_redirects=True, **kwargs)

    monkeypatch.setattr(webparser, "policy_client", fake_client)
    caplog.set_level(logging.INFO, logger="video_extractor")

    douyin_url = f"https://www.douyin.com/video/123?token={CANARY_TOKEN}"
    for fn in (webparser._try_17change, webparser._try_evil0ctal, webparser._try_yujn, webparser._try_tenapi):
        res = fn(douyin_url)
        assert res["ok"] is False
        assert CANARY_COOKIE_PATH not in res["error"]

    assert CANARY_TOKEN not in caplog.text
    assert CANARY_COOKIE_PATH not in caplog.text
    assert "body=" not in caplog.text
    assert "status=200" in caplog.text


def test_douyin_browser_logs_redacted_url_and_exception_type(monkeypatch, caplog):
    class FakePage:
        url = ""

        def on(self, *_a, **_k):
            pass

        async def goto(self, target_url, **_k):
            raise RuntimeError(f"net::ERR_PROXY_CONNECTION_FAILED at {target_url} {CANARY_COOKIE_PATH}")

        async def title(self):
            return ""

        async def content(self):
            return ""

    class FakeContext:
        async def route(self, *_a, **_k):
            pass

        async def add_init_script(self, *_a, **_k):
            pass

        async def new_page(self):
            return FakePage()

        async def close(self):
            pass

    class FakeBrowser:
        async def new_context(self, **_k):
            return FakeContext()

        async def close(self):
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
    caplog.set_level(logging.INFO, logger="video_extractor")

    secret_url = f"https://user:pass@v.douyin.com/demo123?token={CANARY_TOKEN}"
    res = douyin_browser._extract_locked(secret_url)
    assert res["ok"] is False
    assert CANARY_TOKEN not in caplog.text
    assert "user:pass" not in caplog.text
    assert CANARY_COOKIE_PATH not in caplog.text
    assert "douyin-browser mobile goto fail https://v.douyin.com/demo123: RuntimeError" in caplog.text


def test_redact_all_cookie_pairs_and_ipv6_query():
    assert CANARY_TOKEN not in redact_text(f"Cookie: a=b; extra={CANARY_TOKEN}")
    assert CANARY_TOKEN not in redact_text(f"https://[::1]/watch?sig={CANARY_TOKEN}")
    assert CANARY_TOKEN not in redact_url(f"https://user:{CANARY_TOKEN}@[invalid/path")
