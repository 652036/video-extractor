"""lux CLI engine using an administrator-provisioned local binary."""

from __future__ import annotations

from collections import OrderedDict
import hashlib
import hmac
import json
import os
import stat
import subprocess
import sys
import threading
from pathlib import Path

from ..config import ROOT
from ..egress_proxy import get_egress_proxy, proxy_subprocess_env
from ..network import BlockedUrlError, ensure_allowed_url
from ..urls import is_douyin, is_kuaishou
from ..util import platform_of

LUX_VERSION = "0.24.1"
LUX_SHA256_ENV = "VIDEO_EXTRACTOR_LUX_SHA256"

_LUX_CACHE_MAX = 16
_LUX_CACHE_LOCK = threading.Lock()
_LuxFingerprint = tuple[str, int, int, int, int, int, str]
_LUX_READY_CACHE: OrderedDict[_LuxFingerprint, bool] = OrderedDict()
_LUX_VERSION_CACHE: OrderedDict[_LuxFingerprint, str] = OrderedDict()


def clear_lux_cache() -> None:
    """Clear cached lux readiness and version probe results (intended for tests)."""
    with _LUX_CACHE_LOCK:
        _LUX_READY_CACHE.clear()
        _LUX_VERSION_CACHE.clear()


def lux_bin_name() -> str:
    return "lux.exe" if sys.platform == "win32" else "lux"


def lux_bin_path() -> Path:
    return ROOT / "bin" / lux_bin_name()


# Module-level path used by the engine; recomputed for the current OS.
LUX_BIN = lux_bin_path()


def _lux_stat_key(st: os.stat_result) -> tuple[int, int, int, int, int]:
    return st.st_dev, st.st_ino, st.st_ctime_ns, st.st_mtime_ns, st.st_size


def _lux_verified_fingerprint(path: Path | None = None) -> _LuxFingerprint | None:
    path = path or LUX_BIN
    expected = os.environ.get(LUX_SHA256_ENV, "").strip().lower()
    if len(expected) != 64 or any(char not in "0123456789abcdef" for char in expected):
        return None
    try:
        st = path.stat()
    except OSError:
        return None
    if not stat.S_ISREG(st.st_mode):
        return None
    if sys.platform != "win32" and not os.access(path, os.X_OK):
        return None

    stat_key = _lux_stat_key(st)
    fingerprint: _LuxFingerprint = (str(path), *stat_key, expected)
    with _LUX_CACHE_LOCK:
        cached = _LUX_READY_CACHE.get(fingerprint)
        if cached is not None:
            _LUX_READY_CACHE.move_to_end(fingerprint)
            return fingerprint if cached else None

    try:
        digest = hashlib.sha256()
        with path.open("rb") as binary:
            before = _lux_stat_key(os.fstat(binary.fileno()))
            for chunk in iter(lambda: binary.read(1024 * 1024), b""):
                digest.update(chunk)
            after = _lux_stat_key(os.fstat(binary.fileno()))
    except OSError:
        return None

    # A digest is only meaningful for the same file throughout verification.
    try:
        if before != stat_key or after != stat_key or _lux_stat_key(path.stat()) != stat_key:
            return None
    except OSError:
        return None
    ok = hmac.compare_digest(digest.hexdigest(), expected)
    with _LUX_CACHE_LOCK:
        _LUX_READY_CACHE[fingerprint] = ok
        _LUX_READY_CACHE.move_to_end(fingerprint)
        while len(_LUX_READY_CACHE) > _LUX_CACHE_MAX:
            _LUX_READY_CACHE.popitem(last=False)
    return fingerprint if ok else None


def _lux_ready(path: Path | None = None) -> bool:
    return _lux_verified_fingerprint(path) is not None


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
        fingerprint = _lux_verified_fingerprint(LUX_BIN)
        if fingerprint is None:
            return "missing"
        with _LUX_CACHE_LOCK:
            cached = _LUX_VERSION_CACHE.get(fingerprint)
            if cached is not None:
                _LUX_VERSION_CACHE.move_to_end(fingerprint)
                return cached
        try:
            proc = subprocess.run([str(LUX_BIN), "-v"], capture_output=True, text=True, timeout=5)
            line = (proc.stdout or proc.stderr or "").strip().splitlines()
            ver = (line[0] if line else LUX_VERSION)[:80]
        except Exception:
            return LUX_VERSION
        with _LUX_CACHE_LOCK:
            _LUX_VERSION_CACHE[fingerprint] = ver
            _LUX_VERSION_CACHE.move_to_end(fingerprint)
            while len(_LUX_VERSION_CACHE) > _LUX_CACHE_MAX:
                _LUX_VERSION_CACHE.popitem(last=False)
        return ver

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
