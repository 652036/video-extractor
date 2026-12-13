"""lux CLI engine using an administrator-provisioned local binary."""

from __future__ import annotations

import hashlib
import hmac
import json
import os
import subprocess
import sys
from pathlib import Path

from ..config import ROOT
from ..egress_proxy import get_egress_proxy, proxy_subprocess_env
from ..network import BlockedUrlError, ensure_allowed_url
from ..urls import is_douyin, is_kuaishou
from ..util import platform_of

LUX_VERSION = "0.24.1"
LUX_SHA256_ENV = "VIDEO_EXTRACTOR_LUX_SHA256"


def lux_bin_name() -> str:
    return "lux.exe" if sys.platform == "win32" else "lux"


def lux_bin_path() -> Path:
    return ROOT / "bin" / lux_bin_name()


# Module-level path used by the engine; recomputed for the current OS.
LUX_BIN = lux_bin_path()


def _lux_ready(path: Path | None = None) -> bool:
    path = path or LUX_BIN
    if not path.is_file():
        return False
    if sys.platform != "win32" and not os.access(path, os.X_OK):
        return False
    expected = os.environ.get(LUX_SHA256_ENV, "").strip().lower()
    if len(expected) != 64 or any(char not in "0123456789abcdef" for char in expected):
        return False
    try:
        digest = hashlib.sha256()
        with path.open("rb") as binary:
            for chunk in iter(lambda: binary.read(1024 * 1024), b""):
                digest.update(chunk)
    except OSError:
        return False
    return hmac.compare_digest(digest.hexdigest(), expected)


def ensure_lux() -> bool:
    """Verify a local lux binary without downloading or installing one."""
    global LUX_BIN
    LUX_BIN = lux_bin_path()
    return _lux_ready(LUX_BIN)


# Private alias kept for older call sites / start scripts.
_ensure_lux = ensure_lux


def _pick_stream(data: dict) -> tuple[str | None, str, int | None]:
    streams = data.get("streams") or data.get("Stream") or {}
    if not isinstance(streams, dict):
        return None, "mp4", None
    best_url = None
    best_ext = "mp4"
    best_size = -1
    for val in streams.values():
        if not isinstance(val, dict):
            continue
        size = val.get("size") or val.get("Size") or 0
        try:
            size = int(size)
        except Exception:
            size = 0
        ext = str(val.get("ext") or val.get("Ext") or "mp4").lstrip(".")
        url = None
        urls = val.get("urls") or val.get("url") or val.get("URL")
        if isinstance(urls, str):
            url = urls
        elif isinstance(urls, list) and urls:
            first = urls[0]
            if isinstance(first, str):
                url = first
            elif isinstance(first, dict):
                url = first.get("url") or first.get("URL")
        if url and size >= best_size:
            best_url, best_ext, best_size = url, ext or "mp4", size
    return best_url, best_ext, (best_size if best_size > 0 else None)


class LuxEngine:
    name = "lux"
    stage = 30

    def available(self) -> bool:
        return _lux_ready(LUX_BIN)

    def version(self) -> str:
        if not _lux_ready(LUX_BIN):
            return "missing"
        try:
            proc = subprocess.run([str(LUX_BIN), "-v"], capture_output=True, text=True, timeout=5)
            line = (proc.stdout or proc.stderr or "").strip().splitlines()
            return (line[0] if line else LUX_VERSION)[:80]
        except Exception:
            return LUX_VERSION

    def matches(self, url: str) -> bool:
        return is_douyin(url) or is_kuaishou(url)

    def extract(self, url: str) -> dict:
        if not ensure_lux():
            return {"ok": False, "error": "lux 二进制不可用"}
        try:
            ensure_allowed_url(url)
            proxy = get_egress_proxy()
            proc = subprocess.run(
                [str(LUX_BIN), "-j", "-s", url],
                capture_output=True,
                text=True,
                timeout=20,
                env=proxy_subprocess_env(proxy.proxy_url),
            )
        except BlockedUrlError as exc:
            return {"ok": False, "error": str(exc)[:240]}
        except subprocess.TimeoutExpired:
            return {"ok": False, "error": "lux 超时"}
        except Exception as exc:
            return {"ok": False, "error": f"lux: {str(exc)[:160]}"}
        blob = (proc.stdout or "").strip()
        if not blob:
            err = (proc.stderr or "lux 无输出").strip().splitlines()
            return {"ok": False, "error": (err[-1] if err else "lux 无输出")[:240]}
        data = None
        for candidate in (blob, blob[blob.find("{") :] if "{" in blob else "", blob[blob.find("[") :] if "[" in blob else ""):
            if not candidate:
                continue
            try:
                data = json.loads(candidate)
                break
            except json.JSONDecodeError:
                continue
        if isinstance(data, list) and data:
            data = data[0]
        if not isinstance(data, dict):
            return {"ok": False, "error": "lux 无法解析 JSON"}
        if data.get("err"):
            return {"ok": False, "error": str(data.get("err"))[:240]}
        direct, ext, size = _pick_stream(data)
        if not direct:
            return {"ok": False, "error": "lux 未找到媒体流"}
        title = data.get("title") or data.get("Title") or "video"
        site = data.get("site") or data.get("Site") or "lux"
        return {
            "ok": True,
            "title": title,
            "ext": ext or "mp4",
            "filesize": size,
            "thumbnail": None,
            "extractor": self.name,
            "extractor_key": str(site),
            "platform": platform_of(url, str(site)),
            "direct_url": direct,
            "needs_merge": False,
            "page_url": url,
        }


if __name__ == "__main__":
    print(f"bin={lux_bin_path()}")
    print(f"lux_ready={ensure_lux()}")
