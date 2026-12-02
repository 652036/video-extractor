"""Static regression coverage for the optional local lux engine."""

from __future__ import annotations

import hashlib
import json
import sys
from pathlib import Path
from types import SimpleNamespace

from app.engines import lux


def test_missing_lux_is_not_installed(monkeypatch, tmp_path: Path):
    local_bin = tmp_path / lux.lux_bin_name()
    monkeypatch.setattr(lux, "lux_bin_path", lambda: local_bin)
    monkeypatch.setenv(lux.LUX_SHA256_ENV, hashlib.sha256(b"missing").hexdigest())

    assert lux.ensure_lux() is False
    assert not local_bin.exists()
    assert list(tmp_path.iterdir()) == []


def test_administrator_provisioned_lux_remains_available(monkeypatch, tmp_path: Path):
    local_bin = tmp_path / lux.lux_bin_name()
    content = b"administrator-provisioned"
    local_bin.write_bytes(content)
    if sys.platform != "win32":
        local_bin.chmod(0o755)
    monkeypatch.setattr(lux, "lux_bin_path", lambda: local_bin)
    monkeypatch.setenv(lux.LUX_SHA256_ENV, hashlib.sha256(content).hexdigest())

    assert lux.ensure_lux() is True
    assert lux.LuxEngine().available() is True


def test_substituted_lux_is_rejected(monkeypatch, tmp_path: Path):
    local_bin = tmp_path / lux.lux_bin_name()
    local_bin.write_bytes(b"substituted")
    if sys.platform != "win32":
        local_bin.chmod(0o755)
    monkeypatch.setattr(lux, "lux_bin_path", lambda: local_bin)
    monkeypatch.setenv(lux.LUX_SHA256_ENV, hashlib.sha256(b"trusted").hexdigest())

    assert lux.ensure_lux() is False
    assert lux.LuxEngine().available() is False


def test_verified_lux_extraction_remains_supported(monkeypatch, tmp_path: Path):
    local_bin = tmp_path / lux.lux_bin_name()
    content = b"administrator-provisioned"
    local_bin.write_bytes(content)
    if sys.platform != "win32":
        local_bin.chmod(0o755)
    monkeypatch.setattr(lux, "lux_bin_path", lambda: local_bin)
    monkeypatch.setenv(lux.LUX_SHA256_ENV, hashlib.sha256(content).hexdigest())
    calls = []

    def fake_run(args, **_kwargs):
        calls.append(args)
        payload = {
            "title": "video",
            "site": "douyin",
            "streams": {
                "default": {
                    "url": "https://cdn.example/video.mp4",
                    "size": 123,
                    "ext": "mp4",
                }
            },
        }
        return SimpleNamespace(stdout=json.dumps(payload), stderr="", returncode=0)

    monkeypatch.setattr(lux.subprocess, "run", fake_run)
    url = "https://www.douyin.com/video/123"

    result = lux.LuxEngine().extract(url)

    assert result["ok"] is True
    assert result["direct_url"] == "https://cdn.example/video.mp4"
    assert calls == [[str(local_bin), "-j", "-s", url]]


def test_unpinned_lux_is_never_executed(monkeypatch, tmp_path: Path):
    local_bin = tmp_path / lux.lux_bin_name()
    local_bin.write_bytes(b"legacy-unverified")
    if sys.platform != "win32":
        local_bin.chmod(0o755)
    monkeypatch.setattr(lux, "lux_bin_path", lambda: local_bin)
    monkeypatch.setattr(lux, "LUX_BIN", local_bin)
    monkeypatch.delenv(lux.LUX_SHA256_ENV, raising=False)

    def unexpected_run(*_args, **_kwargs):
        raise AssertionError("subprocess must not run without a pinned lux digest")

    monkeypatch.setattr(lux.subprocess, "run", unexpected_run)

    assert lux.LuxEngine().available() is False
    assert lux.LuxEngine().version() == "missing"
    result = lux.LuxEngine().extract("https://www.douyin.com/video/123")

    assert result == {"ok": False, "error": "lux 二进制不可用"}
