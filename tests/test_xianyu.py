"""Unit and endpoint tests for Xianyu (闲鱼 / goofish.com) video extraction."""

from __future__ import annotations

from http.cookiejar import Cookie, CookieJar
from pathlib import Path
import sys
from types import SimpleNamespace

from fastapi.testclient import TestClient
import httpx
import pytest

from app.cookies import CookieOpts, cookies_for_domains
from app.engines import xianyu
from app.engines.xianyu import (
    XianyuEngine,
    _build_playwright_cookies,
    _extract_via_mtop,
    parse_video_query,
    parse_xianyu_detail,
)
from app.main import app
from app.network import policy_client
from app.urls import (
    expand_share_url,
    extract_tb_js_redirect,
    is_xianyu,
    xianyu_item_id_of,
)
from app.util import extract_url, platform_of


pytestmark = pytest.mark.usefixtures("mock_public_dns")


def test_extract_xianyu_share_text_and_js_redirect():
    slogan = (
        "【闲鱼】https://m.tb.cn/h.jKTfz9p?tk=D3k36h8HJSG CZ057 "
        "「快来捡漏【逆战NZ功能齐全，适合PVP用，专业冲分，数据稳，包更新。】」点击链接直接打开"
    )
    url = extract_url(slogan)
    assert url == "https://m.tb.cn/h.jKTfz9p?tk=D3k36h8HJSG"

    html = (
        "<script>var shortName = 'h.jKTfz9p'; "
        "var url = 'https://h5.m.goofish.com/item?forceFlush=1&itemId=1101224115545&hitNativeDetail=true';</script>"
    )
    redirected = extract_tb_js_redirect(html)
    assert redirected == "https://h5.m.goofish.com/item?forceFlush=1&itemId=1101224115545&hitNativeDetail=true"
    assert is_xianyu(redirected)
    assert xianyu_item_id_of(redirected) == "1101224115545"
    assert platform_of(redirected) == "闲鱼"


def test_xianyu_host_boundaries_and_item_id():
    assert is_xianyu("https://www.goofish.com/item?id=1101224115545")
    assert is_xianyu("https://h5.m.goofish.com/item?itemId=1101224115545")
    assert is_xianyu("https://www.goofish.com./item?id=1101224115545")
    assert is_xianyu("https://2.taobao.com/item.htm?id=1101224115545")
    assert not is_xianyu("https://notgoofish.com/item?id=1101224115545")
    assert not is_xianyu("https://goofish.com.example.invalid/item?id=1101224115545")
    assert not is_xianyu("https://www.douyin.com/video/1101224115545")

    assert xianyu_item_id_of("https://www.goofish.com/item?id=1101224115545") == "1101224115545"
    assert xianyu_item_id_of("https://h5.m.goofish.com/item?forceFlush=1&itemId=99887766") == "99887766"
    assert xianyu_item_id_of("https://www.goofish.com/item/12345678") == "12345678"


def test_expand_share_url_normalizes_xianyu(monkeypatch):
    monkeypatch.setattr(
        "app.urls._follow_tb_short",
        lambda _u: "https://h5.m.goofish.com/item?forceFlush=1&itemId=1101224115545&needNotPreGet=true",
    )
    resolved = expand_share_url("https://m.tb.cn/h.jKTfz9p?tk=D3k36h8HJSG")
    assert resolved == "https://www.goofish.com/item?id=1101224115545"


def test_parse_xianyu_detail_video_and_hd_query():
    detail_payload = {
        "api": "mtop.taobao.idle.pc.detail",
        "ret": ["SUCCESS::调用成功"],
        "data": {
            "itemDO": {
                "itemId": "1101224115545",
                "title": "闲鱼实拍视频测试商品",
                "videoPlayInfo": {
                    "url": "//img.alicdn.com/bao/uploaded/cover.jpg",
                    "playUrl": "https://cloud.video.taobao.com/play/u/123/p/1/e/6/t/1/sd_video.mp4",
                    "mtsVid": "456789012345",
                },
                "imageInfos": [{"url": "http://img.alicdn.com/bao/uploaded/p1.jpg"}],
            }
        },
    }
    parsed = parse_xianyu_detail(detail_payload, "https://www.goofish.com/item?id=1101224115545")
    assert parsed is not None
    assert parsed["ok"] is True
    assert parsed["title"] == "闲鱼实拍视频测试商品"
    assert parsed["platform"] == "闲鱼"
    assert parsed["thumbnail"] == "https://img.alicdn.com/bao/uploaded/cover.jpg"
    assert parsed["direct_url"] == "https://cloud.video.taobao.com/play/u/123/p/1/e/6/t/1/sd_video.mp4"
    assert parsed["_mts_vid"] == "456789012345"

    vq_payload = {
        "api": "mtop.idle.cloud.video.query",
        "ret": ["SUCCESS::调用成功"],
        "data": {
            "cdnVideo": {
                "resources": [
                    {"video_url": "https://cloud.video.taobao.com/play/u/123/p/1/e/6/t/1/hd_video.mp4"}
                ]
            }
        },
    }
    assert parse_video_query(vq_payload) == "https://cloud.video.taobao.com/play/u/123/p/1/e/6/t/1/hd_video.mp4"

    # H5 guest share API uses camelCase `itemDo` and `sd480pUrl` / `ld320pUrl`
    h5_payload = {
        "api": "mtop.taobao.idle.awesome.detail",
        "ret": ["SUCCESS::调用成功"],
        "data": {
            "itemDo": {
                "itemId": "1101224115545",
                "desc": "闲鱼H5分享页视频",
                "videoPlayInfo": {
                    "url": "https://img.alicdn.com/h5cover.jpg",
                    "sd480pUrl": "https://cloud.video.taobao.com/play/u/1/p/1/e/6/t/1/sd480.mp4",
                    "ld320pUrl": "https://cloud.video.taobao.com/play/u/1/p/1/e/6/t/1/ld320.mp4",
                },
            }
        },
    }
    h5_parsed = parse_xianyu_detail(h5_payload, "https://h5.m.goofish.com/item?id=1101224115545")
    assert h5_parsed is not None
    assert h5_parsed["ok"] is True
    assert h5_parsed["title"] == "闲鱼H5分享页视频"
    assert h5_parsed["direct_url"].endswith("/sd480.mp4")


def test_parse_xianyu_detail_image_only_and_risk_block():
    image_only = {
        "ret": ["SUCCESS::调用成功"],
        "data": {
            "itemDO": {
                "itemId": "1101224115545",
                "title": "纯图文商品",
                "imageInfos": [{"url": "https://img.alicdn.com/a.jpg"}],
            }
        },
    }
    res = parse_xianyu_detail(image_only, "https://www.goofish.com/item?id=1101224115545")
    assert res is not None
    assert res["ok"] is False
    assert res.get("no_video") is True
    assert not res.get("needs_cookie")

    risk_blocked = {
        "api": "mtop.taobao.idle.pc.detail",
        "ret": ["RGV587_ERROR::SM::哎哟喂,被挤爆啦,请稍后重试!"],
        "data": {"url": "https://passport.goofish.com/mini_login.htm"},
    }
    res2 = parse_xianyu_detail(risk_blocked, "https://www.goofish.com/item?id=1101224115545")
    assert res2 is not None
    assert res2["ok"] is False
    assert res2.get("needs_cookie") is True


def test_cookies_for_domains_filters_netscape(tmp_path: Path):
    cookie_file = tmp_path / "cookies.txt"
    cookie_file.write_text(
        "# Netscape HTTP Cookie File\n"
        ".goofish.com\tTRUE\t/\tFALSE\t0\t_m_h5_tk\tabc_123\n"
        "#HttpOnly_.taobao.com\tTRUE\t/\tTRUE\t0\tcookie2\tsecval\n"
        ".other.com\tTRUE\t/\tFALSE\t0\tignore\t1\n",
        encoding="utf-8",
    )
    loaded = cookies_for_domains(("goofish.com", "taobao.com"), CookieOpts(cookiefile=str(cookie_file)))
    names = {c["name"]: c["value"] for c in loaded}
    assert names == {"_m_h5_tk": "abc_123", "cookie2": "secval"}


def test_xianyu_end_to_end_parse_endpoint(monkeypatch):
    monkeypatch.setattr(
        "app.urls._follow_tb_short",
        lambda _u: "https://h5.m.goofish.com/item?itemId=1101224115545",
    )
    monkeypatch.setattr(
        "app.engines.xianyu._extract_via_mtop",
        lambda item_id, page_url, _cookies: {
            "ok": True,
            "title": "逆战NZ演示视频",
            "ext": "mp4",
            "filesize": None,
            "thumbnail": "https://img.alicdn.com/cover.jpg",
            "extractor": "xianyu",
            "extractor_key": "Xianyu",
            "platform": "闲鱼",
            "direct_url": "https://cloud.video.taobao.com/play/u/1/p/1/e/6/t/1/demo.mp4",
            "needs_merge": False,
            "page_url": page_url,
            "http_headers": {"Referer": "https://www.goofish.com/"},
        },
    )
    # Reset cached engines so XianyuEngine is definitely included
    monkeypatch.setattr("app.extract._ENGINES", [XianyuEngine()])

    async def run_inline(engine, url: str, _timeout: float):
        return engine.extract(url)

    async def expand_inline(url: str):
        return expand_share_url(url)

    monkeypatch.setattr("app.extract._expand_share", expand_inline)
    monkeypatch.setattr("app.extract._run_engine", run_inline)
    with TestClient(app) as client:
        r = client.post(
            "/api/parse",
            json={
                "url": "【闲鱼】https://m.tb.cn/h.jKTfz9p?tk=D3k36h8HJSG CZ057 「快来捡漏」点击链接直接打开"
            },
        )
        assert r.status_code == 200
        body = r.json()
        assert body["ok"] is True
        assert body["platform"] == "闲鱼"
        assert body["extractor"] == "xianyu"
        assert body["direct_url"].endswith("/demo.mp4")
        assert body["thumbnail"] == "https://img.alicdn.com/cover.jpg"


def test_cookies_for_domains_preserves_security_flags_and_filters_expired(tmp_path: Path):
    cookie_file = tmp_path / "cookies.txt"
    cookie_file.write_text(
        "# Netscape HTTP Cookie File\n"
        "#HttpOnly_goofish.com\tFALSE\t/\tTRUE\t4102444800\thostonly_sec\tINERT_HOSTONLY_MARKER\n"
        ".goofish.com\tTRUE\t/\tFALSE\t1\texpired_tok\tINERT_EXPIRED_MARKER\n"
        ".goofish.com\tTRUE\t/\tTRUE\t4102444800\tsecure_dom\tINERT_SECURE_MARKER\n"
        ".goofish.com\tTRUE\t/\tFALSE\t0\tsession_zero\tINERT_SESSION_ZERO\n"
        ".goofish.com\tTRUE\t/\tFALSE\t\tsession_blank\tINERT_SESSION_BLANK\n"
        ".unrelated.test\tTRUE\t/\tFALSE\t4102444800\tunrelated\tINERT_UNRELATED\n",
        encoding="utf-8",
    )
    loaded = cookies_for_domains(("goofish.com", "taobao.com"), CookieOpts(cookiefile=str(cookie_file)))
    by_name = {c["name"]: c for c in loaded}

    assert "expired_tok" not in by_name
    assert "unrelated" not in by_name
    assert by_name["hostonly_sec"] == {
        "name": "hostonly_sec",
        "value": "INERT_HOSTONLY_MARKER",
        "domain": "goofish.com",
        "path": "/",
        "hostOnly": True,
        "secure": True,
        "httpOnly": True,
        "expires": 4102444800,
    }
    assert by_name["secure_dom"] == {
        "name": "secure_dom",
        "value": "INERT_SECURE_MARKER",
        "domain": ".goofish.com",
        "path": "/",
        "hostOnly": False,
        "secure": True,
        "httpOnly": False,
        "expires": 4102444800,
    }
    assert by_name["session_zero"]["expires"] is None
    assert by_name["session_blank"]["expires"] is None


def test_cookies_for_domains_browser_jar_filters_expired_and_preserves_flags(monkeypatch):
    jar = CookieJar()
    jar.set_cookie(Cookie(
        0, "hostonly_sec", "INERT_HOSTONLY_MARKER", None, False,
        "goofish.com", False, False, "/", True, True, 4102444800, False, None, None, {"HttpOnly": None},
    ))
    jar.set_cookie(Cookie(
        0, "expired_tok", "INERT_EXPIRED_MARKER", None, False,
        ".goofish.com", True, True, "/", True, False, 1, False, None, None, {},
    ))
    jar.set_cookie(Cookie(
        0, "secure_dom", "INERT_SECURE_MARKER", None, False,
        ".taobao.com", True, True, "/item", True, True, None, True, None, None, {},
    ))
    jar.set_cookie(Cookie(
        0, "other_dom", "INERT_OTHER", None, False,
        ".other.test", True, True, "/", True, False, 4102444800, False, None, None, {},
    ))

    stub_ytdlp_cookies = SimpleNamespace(extract_cookies_from_browser=lambda *a, **kw: jar)
    monkeypatch.setitem(sys.modules, "yt_dlp.cookies", stub_ytdlp_cookies)

    loaded = cookies_for_domains(("goofish.com", "taobao.com"), CookieOpts(cookies_from_browser="chrome"))
    by_name = {c["name"]: c for c in loaded}

    assert set(by_name) == {"hostonly_sec", "secure_dom"}
    assert by_name["hostonly_sec"]["hostOnly"] is True
    assert by_name["hostonly_sec"]["secure"] is True
    assert by_name["hostonly_sec"]["httpOnly"] is True
    assert by_name["hostonly_sec"]["domain"] == "goofish.com"
    assert by_name["hostonly_sec"]["expires"] == 4102444800

    assert by_name["secure_dom"]["hostOnly"] is False
    assert by_name["secure_dom"]["secure"] is True
    assert by_name["secure_dom"]["httpOnly"] is False
    assert by_name["secure_dom"]["domain"] == ".taobao.com"
    assert by_name["secure_dom"]["path"] == "/item"
    assert by_name["secure_dom"]["expires"] is None


def test_xianyu_mtop_enforces_cookie_scope_across_redirects_via_api_parse(tmp_path: Path, monkeypatch):
    cookie_file = tmp_path / "cookies.txt"
    cookie_file.write_text(
        "# Netscape HTTP Cookie File\n"
        "#HttpOnly_goofish.com\tFALSE\t/\tTRUE\t4102444800\thostonly_sec\tINERT_HOSTONLY_MARKER\n"
        ".goofish.com\tTRUE\t/\tFALSE\t1\texpired_tok\tINERT_EXPIRED_MARKER\n"
        ".goofish.com\tTRUE\t/\tTRUE\t4102444800\tsecure_dom\tINERT_SECURE_MARKER\n"
        ".unrelated.test\tTRUE\t/\tFALSE\t4102444800\tunrelated\tINERT_UNRELATED_MARKER\n",
        encoding="utf-8",
    )

    seen: list[tuple[str, str]] = []
    detail_payload = {
        "api": "mtop.taobao.idle.pc.detail",
        "ret": ["SUCCESS::调用成功"],
        "data": {
            "itemDO": {
                "itemId": "1101224115545",
                "title": "闲鱼作用域测试商品",
                "videoPlayInfo": {
                    "playUrl": "https://cloud.video.taobao.com/play/u/1/p/1/e/6/t/1/scoped.mp4",
                },
            }
        },
    }

    def handler(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        seen.append((url, request.headers.get("cookie", "")))
        if url.startswith("https://h5api.m.goofish.com/"):
            return httpx.Response(302, headers={"Location": "http://h5api.m.goofish.com/downgraded"})
        if url == "http://h5api.m.goofish.com/downgraded":
            return httpx.Response(200, json=detail_payload)
        raise AssertionError(f"unexpected request: {url}")

    monkeypatch.setattr(
        xianyu,
        "policy_client",
        lambda **kwargs: policy_client(transport=httpx.MockTransport(handler), **kwargs),
    )
    monkeypatch.setattr("app.extract._ENGINES", [XianyuEngine()])

    async def run_inline(engine, url: str, _timeout: float):
        return engine.extract(url)

    async def expand_inline(url: str):
        return url

    monkeypatch.setattr("app.extract._expand_share", expand_inline)
    monkeypatch.setattr("app.extract._run_engine", run_inline)

    with TestClient(app, client=("127.0.0.1", 50000)) as client:
        r = client.post(
            "/api/parse",
            json={
                "url": "https://www.goofish.com/item?id=1101224115545",
                "cookies_path": str(cookie_file),
            },
        )
        assert r.status_code == 200
        body = r.json()
        assert body["ok"] is True
        assert body["direct_url"].endswith("/scoped.mp4")

    https_reqs = [hdr for u, hdr in seen if u.startswith("https://h5api.m.goofish.com/")]
    http_reqs = [hdr for u, hdr in seen if u == "http://h5api.m.goofish.com/downgraded"]
    assert https_reqs and http_reqs

    for hdr in https_reqs:
        assert "INERT_SECURE_MARKER" in hdr
        assert "INERT_HOSTONLY_MARKER" not in hdr
        assert "INERT_EXPIRED_MARKER" not in hdr
        assert "INERT_UNRELATED_MARKER" not in hdr

    for hdr in http_reqs:
        assert "INERT_SECURE_MARKER" not in hdr
        assert "INERT_HOSTONLY_MARKER" not in hdr
        assert "INERT_EXPIRED_MARKER" not in hdr
        assert "INERT_UNRELATED_MARKER" not in hdr


def test_xianyu_mtop_drops_malformed_dict_cookies_without_unscoped_fallback(monkeypatch):
    seen: list[str] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(request.headers.get("cookie", ""))
        return httpx.Response(200, json={
            "ret": ["SUCCESS::调用成功"],
            "data": {
                "itemDO": {
                    "itemId": "1101224115545",
                    "title": "ok",
                    "videoPlayInfo": {"playUrl": "https://cloud.video.taobao.com/play/u/1/p/1/e/6/t/1/ok.mp4"},
                }
            },
        })

    monkeypatch.setattr(
        xianyu,
        "policy_client",
        lambda **kwargs: policy_client(transport=httpx.MockTransport(handler), **kwargs),
    )

    res = _extract_via_mtop(
        "1101224115545",
        "https://www.goofish.com/item?id=1101224115545",
        [
            {"name": "no_domain", "value": "BAD_NODOMAIN", "domain": "", "path": "/"},
            {"name": "bad_path", "value": "BAD_PATH", "domain": ".goofish.com", "path": "relative"},
            {"name": "good_tok", "value": "GOOD_VAL", "domain": ".goofish.com", "path": "/", "hostOnly": False},
        ],
    )
    assert res is not None and res["ok"] is True
    assert seen
    assert "GOOD_VAL" in seen[0]
    assert "BAD_NODOMAIN" not in seen[0]
    assert "BAD_PATH" not in seen[0]


def test_build_playwright_cookies_preserves_security_flags_and_host_only():
    pw = _build_playwright_cookies([
        {
            "name": "hostonly_sec",
            "value": "INERT_HOSTONLY_MARKER",
            "domain": "goofish.com",
            "path": "/",
            "hostOnly": True,
            "secure": True,
            "httpOnly": True,
            "expires": 4102444800,
        },
        {
            "name": "dom_session",
            "value": "INERT_SESSION",
            "domain": ".goofish.com",
            "path": "/item",
            "hostOnly": False,
            "secure": False,
            "httpOnly": False,
            "expires": None,
        },
        {
            "name": "expired_tok",
            "value": "INERT_EXPIRED",
            "domain": ".goofish.com",
            "path": "/",
            "hostOnly": False,
            "secure": False,
            "httpOnly": False,
            "expires": 1,
        },
        {
            "name": "malformed",
            "value": "BAD",
            "domain": "",
            "path": "/",
        },
    ])
    assert pw == [
        {
            "name": "hostonly_sec",
            "value": "INERT_HOSTONLY_MARKER",
            "domain": "goofish.com",
            "path": "/",
            "secure": True,
            "httpOnly": True,
            "expires": 4102444800,
        },
        {
            "name": "dom_session",
            "value": "INERT_SESSION",
            "domain": ".goofish.com",
            "path": "/item",
            "secure": False,
            "httpOnly": False,
        },
    ]
