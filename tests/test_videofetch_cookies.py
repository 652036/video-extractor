"""Offline unit tests for VideofetchEngine Kuaishou cookie scoping."""

from __future__ import annotations

from http.cookiejar import CookieJar
from pathlib import Path
import sys
from types import ModuleType, SimpleNamespace

import requests

import app.cookies as cookies_mod
from app.cookies import CookieOpts, MAX_COOKIE_FILE_BYTES, cookie_scope
from app.engines import videofetch_engine
from app.engines.videofetch_engine import VideofetchEngine


SYNTHETIC_COOKIES = (
    "# Netscape HTTP Cookie File\n"
    ".example-unrelated.test\tTRUE\t/\tFALSE\t4102444800\tunrelated\tUNRELATED_MARKER\n"
    ".kuaishou.com\tTRUE\t/\tFALSE\t1\texpired\tEXPIRED_MARKER\n"
    ".kuaishou.com\tTRUE\t/private\tFALSE\t4102444800\tprivate_tok\tPATH_MARKER\n"
    ".kuaishou.com\tTRUE\t/\tTRUE\t4102444800\tsecure_tok\tSECURE_MARKER\n"
    ".kuaishou.com\tTRUE\t/\tFALSE\t4102444800\tks_tok\tKS_MARKER\n"
)


def _install_stub_kuaishou(monkeypatch, *, on_parse, on_download=None):
    class StubKuaishouVideoClient:
        def __init__(self, **kwargs):
            self.kwargs = kwargs

        def _parsefromurlusingrequests(self, page, request_overrides=None):
            return on_parse(page, request_overrides)

        def download(self, infos):
            if on_download is not None:
                on_download(infos)

    videodl_mod = ModuleType("videodl")
    modules_mod = ModuleType("videodl.modules")
    sources_mod = ModuleType("videodl.modules.sources")
    kuaishou_mod = ModuleType("videodl.modules.sources.kuaishou")
    kuaishou_mod.KuaishouVideoClient = StubKuaishouVideoClient

    monkeypatch.setitem(sys.modules, "videodl", videodl_mod)
    monkeypatch.setitem(sys.modules, "videodl.modules", modules_mod)
    monkeypatch.setitem(sys.modules, "videodl.modules.sources", sources_mod)
    monkeypatch.setitem(sys.modules, "videodl.modules.sources.kuaishou", kuaishou_mod)


def _cookie_header(jar: CookieJar, url: str) -> str:
    session = requests.Session()
    prepared = session.prepare_request(requests.Request("GET", url, cookies=jar))
    return prepared.headers.get("Cookie", "")


def test_httpx_cookie_dict_is_removed():
    assert not hasattr(cookies_mod, "httpx_cookie_dict")


def test_videofetch_extract_uses_scoped_kuaishou_cookie_jar(tmp_path: Path, monkeypatch):
    cookie_file = tmp_path / "cookies.txt"
    cookie_file.write_text(SYNTHETIC_COOKIES, encoding="utf-8")
    captured: list[tuple[str, dict | None]] = []

    def on_parse(page: str, request_overrides: dict | None):
        captured.append((page, request_overrides))
        return [
            SimpleNamespace(
                with_valid_download_url=True,
                source="KuaishouVideoClient",
                title="Synthetic Kuaishou",
                ext="mp4",
                download_url="https://cdn.kuaishou.com/synthetic.mp4",
                cover_url="https://cdn.kuaishou.com/cover.jpg",
                err_msg=None,
            )
        ]

    _install_stub_kuaishou(monkeypatch, on_parse=on_parse)

    with cookie_scope(CookieOpts(cookiefile=str(cookie_file))):
        res = VideofetchEngine().extract("https://www.kuaishou.com/short-video/3x1234567890")

    assert res["ok"] is True
    assert len(captured) == 1
    page, overrides = captured[0]
    assert page == "https://www.kuaishou.com/short-video/3x1234567890"
    assert overrides is not None
    jar = overrides["cookies"]
    assert isinstance(jar, CookieJar)

    jar_names = {c.name for c in jar}
    assert "unrelated" not in jar_names
    assert "expired" not in jar_names
    assert {"ks_tok", "secure_tok", "private_tok"} == jar_names

    https_header = _cookie_header(jar, page)
    assert "KS_MARKER" in https_header
    assert "SECURE_MARKER" in https_header
    assert "UNRELATED_MARKER" not in https_header
    assert "EXPIRED_MARKER" not in https_header
    assert "PATH_MARKER" not in https_header

    http_header = _cookie_header(jar, "http://www.kuaishou.com/short-video/3x1234567890")
    assert "KS_MARKER" in http_header
    assert "SECURE_MARKER" not in http_header
    assert "PATH_MARKER" not in http_header

    private_header = _cookie_header(jar, "https://www.kuaishou.com/private/video")
    assert "PATH_MARKER" in private_header
    assert "KS_MARKER" in private_header

    assert _cookie_header(jar, "https://example-unrelated.test/") == ""


def test_videofetch_download_to_uses_scoped_kuaishou_cookie_jar(tmp_path: Path, monkeypatch):
    cookie_file = tmp_path / "cookies.txt"
    cookie_file.write_text(SYNTHETIC_COOKIES, encoding="utf-8")
    saved = tmp_path / "out.mp4"
    captured_overrides: list[dict | None] = []

    def on_parse(page: str, request_overrides: dict | None):
        captured_overrides.append(request_overrides)
        return [SimpleNamespace(save_path=str(saved))]

    _install_stub_kuaishou(monkeypatch, on_parse=on_parse, on_download=lambda _infos: None)

    with cookie_scope(CookieOpts(cookiefile=str(cookie_file))):
        path = VideofetchEngine().download_to(
            "https://www.kuaishou.com/short-video/3x1234567890",
            str(tmp_path),
        )

    assert path == str(saved)
    assert len(captured_overrides) == 1
    assert captured_overrides[0] is not None
    jar = captured_overrides[0]["cookies"]
    assert isinstance(jar, CookieJar)
    header = _cookie_header(jar, "https://www.kuaishou.com/short-video/3x1234567890")
    assert "KS_MARKER" in header
    assert "UNRELATED_MARKER" not in header
    assert "EXPIRED_MARKER" not in header
    assert "PATH_MARKER" not in header


def test_videofetch_overrides_handles_empty_missing_oversized_and_malformed_files(tmp_path: Path):
    with cookie_scope(CookieOpts()):
        assert videofetch_engine._overrides() == {}

    with cookie_scope(CookieOpts(cookiefile=str(tmp_path / "missing.txt"))):
        assert videofetch_engine._overrides() == {}

    unrelated_only = tmp_path / "unrelated.txt"
    unrelated_only.write_text(
        "# Netscape HTTP Cookie File\n"
        ".example-unrelated.test\tTRUE\t/\tFALSE\t4102444800\tunrelated\tUNRELATED_MARKER\n",
        encoding="utf-8",
    )
    with cookie_scope(CookieOpts(cookiefile=str(unrelated_only))):
        assert videofetch_engine._overrides() == {}

    malformed = tmp_path / "malformed.txt"
    malformed.write_text('[{"name": "ks", "value": "bad"}]', encoding="utf-8")
    with cookie_scope(CookieOpts(cookiefile=str(malformed))):
        assert videofetch_engine._overrides() == {}

    oversized = tmp_path / "oversized.txt"
    oversized.write_bytes(b"# Netscape HTTP Cookie File\n" + b"#" * MAX_COOKIE_FILE_BYTES)
    with cookie_scope(CookieOpts(cookiefile=str(oversized))):
        assert videofetch_engine._overrides() == {}
