"""Optional user-supplied cookies. Local file or local browser only."""

from __future__ import annotations

import logging
import os
import re
import tempfile
import threading
from collections import OrderedDict
from contextlib import contextmanager
from contextvars import ContextVar
from dataclasses import dataclass
from http.cookiejar import Cookie, CookieJar, DefaultCookiePolicy
from pathlib import Path

from .config import BROWSER_CHOICES, COOKIE_UPLOAD_DIR, COOKIES_FILE, COOKIES_FROM_BROWSER

log = logging.getLogger("video_extractor")

_CTX: ContextVar[CookieOpts | None] = ContextVar("cookie_opts", default=None)

NETSCAPE_HINT = re.compile(r"(^# Netscape HTTP Cookie File)|(\t(TRUE|FALSE)\t)", re.I | re.M)
JSON_HINT = re.compile(r"^\s*[\[{]")
MAX_COOKIE_FILE_BYTES = 2 * 1024 * 1024


@dataclass(frozen=True)
class CookieOpts:
    cookiefile: str | None = None
    cookies_from_browser: str | None = None

    def configured(self) -> bool:
        return bool(self.cookiefile or self.cookies_from_browser)

    @classmethod
    def from_env(cls) -> CookieOpts:
        path = COOKIES_FILE
        if path and not Path(path).is_file():
            log.warning("VIDEO_EXTRACTOR_COOKIES path missing: %s", path)
            path = None
        browser = COOKIES_FROM_BROWSER
        if browser:
            err = validate_browser(browser)
            if err:
                log.warning("ignore COOKIES_FROM_BROWSER: %s", err)
                browser = None
        return cls(cookiefile=path, cookies_from_browser=browser)


def current() -> CookieOpts:
    return _CTX.get() or CookieOpts.from_env()


@contextmanager
def cookie_scope(opts: CookieOpts):
    token = _CTX.set(opts)
    try:
        yield
    finally:
        _CTX.reset(token)


def validate_browser(value: str) -> str | None:
    raw = (value or "").strip()
    if not raw:
        return None
    name = raw.split(":", 1)[0].strip().lower()
    if name not in BROWSER_CHOICES:
        return f"不支持的浏览器：{name}（可选：{', '.join(BROWSER_CHOICES)}）"
    return None


def validate_netscape(text: str) -> str | None:
    sample = (text or "").lstrip("\ufeff")
    if not sample.strip():
        return "cookies 文件为空"
    if JSON_HINT.match(sample):
        return "需要 Netscape 格式，不要上传 JSON。可用浏览器扩展「Get cookies.txt LOCALLY」导出"
    if NETSCAPE_HINT.search(sample):
        return None
    for line in sample.splitlines():
        if line.startswith("#") or not line.strip():
            continue
        parts = line.split("\t")
        if len(parts) >= 7:
            return None
    return "不是 Netscape cookies.txt（需要 # Netscape HTTP Cookie File 或制表符字段）"


def _validate_cookie_data(data: bytes) -> None:
    if len(data) > MAX_COOKIE_FILE_BYTES:
        raise ValueError("cookies 文件过大")
    text = data.decode("utf-8", errors="replace")
    err = validate_netscape(text)
    if err:
        raise ValueError(err)


def save_uploaded_cookies(data: bytes) -> str:
    _validate_cookie_data(data)
    COOKIE_UPLOAD_DIR.mkdir(parents=True, exist_ok=True)
    fd, name = tempfile.mkstemp(prefix="c_", suffix=".txt", dir=str(COOKIE_UPLOAD_DIR))
    try:
        os.write(fd, data)
    finally:
        os.close(fd)
    path = Path(name)
    path.chmod(0o600)
    return str(path)


def resolve_local_path(path: str | None) -> str | None:
    if not path:
        return None
    p = Path(path).expanduser()
    if not p.is_file():
        raise ValueError("本机 cookies 路径不存在")
    with p.open("rb") as cookie_file:
        data = cookie_file.read(MAX_COOKIE_FILE_BYTES + 1)
    _validate_cookie_data(data)
    return str(p.resolve())


def ytdlp_cookie_opts(opts: CookieOpts | None = None) -> dict:
    opts = opts or current()
    out: dict = {}
    if opts.cookiefile:
        out["cookiefile"] = opts.cookiefile
    if opts.cookies_from_browser:
        parts = [p if p else None for p in opts.cookies_from_browser.split(":")]
        out["cookiesfrombrowser"] = tuple(parts)
    return out


def httpx_cookie_dict(opts: CookieOpts | None = None) -> dict[str, str]:
    """Name->value from a Netscape file only. Browser extract is yt-dlp-only."""
    opts = opts or current()
    if not opts.cookiefile:
        return {}
    out: dict[str, str] = {}
    try:
        text = Path(opts.cookiefile).read_text(encoding="utf-8", errors="replace")
    except OSError:
        return {}
    for raw in text.splitlines():
        line = raw[len("#HttpOnly_") :] if raw.startswith("#HttpOnly_") else raw
        if not line or line.startswith("#"):
            continue
        parts = line.split("\t")
        if len(parts) < 7:
            continue
        name, value = parts[5], parts[6]
        if name:
            out[name] = value
    return out


_COOKIE_CACHE_MAX = 64
_COOKIE_CACHE_LOCK = threading.Lock()
_ParsedCookie = tuple[str, str, str, bool, str, bool, int | None, bool]
_COOKIE_CACHE: OrderedDict[tuple[str, int, int], tuple[_ParsedCookie, ...]] = OrderedDict()


def _new_cookie_jar() -> CookieJar:
    return CookieJar(policy=DefaultCookiePolicy(
        strict_ns_domain=DefaultCookiePolicy.DomainStrictNonDomain,
    ))


def _parse_netscape_cookies(data: bytes) -> tuple[_ParsedCookie, ...]:
    _validate_cookie_data(data)
    parsed: list[_ParsedCookie] = []
    for raw in data.decode("utf-8", errors="replace").lstrip("\ufeff").splitlines():
        http_only = raw.startswith("#HttpOnly_")
        line = raw[len("#HttpOnly_") :] if http_only else raw
        if not line or line.startswith("#"):
            continue
        parts = line.split("\t")
        if len(parts) != 7:
            continue
        domain, include_subdomains, path, secure, expires, name, value = parts
        include_subdomains, secure = include_subdomains.upper(), secure.upper()
        domain = domain.strip().lower().lstrip(".")
        if (not domain or not name or not path.startswith("/")
                or include_subdomains not in {"TRUE", "FALSE"}
                or secure not in {"TRUE", "FALSE"}):
            continue
        try:
            # Netscape exports commonly use zero (or an empty field) for sessions.
            expiry = None if expires in {"", "0"} else int(expires)
        except ValueError:
            continue
        parsed.append((
            name,
            value,
            domain,
            include_subdomains == "TRUE",
            path,
            secure == "TRUE",
            expiry,
            http_only,
        ))
    return tuple(parsed)


def httpx_cookie_jar(opts: CookieOpts | None = None) -> CookieJar:
    """Load file cookies with their scope intact; browser extraction stays yt-dlp-only."""
    jar = _new_cookie_jar()
    opts = opts or current()
    if not opts.cookiefile:
        return jar
    try:
        resolved = str(Path(opts.cookiefile).resolve())
        st = os.stat(resolved)
    except OSError:
        return jar

    cache_key = (resolved, st.st_mtime_ns, st.st_size)
    with _COOKIE_CACHE_LOCK:
        entries = _COOKIE_CACHE.get(cache_key)
        if entries is not None:
            _COOKIE_CACHE.move_to_end(cache_key)

    if entries is None:
        try:
            with open(resolved, "rb") as cookie_file:
                fstat = os.fstat(cookie_file.fileno())
                data = cookie_file.read(MAX_COOKIE_FILE_BYTES + 1)
        except OSError:
            return jar
        entries = _parse_netscape_cookies(data)
        final_key = (resolved, fstat.st_mtime_ns, fstat.st_size)
        with _COOKIE_CACHE_LOCK:
            stale_keys = [k for k in _COOKIE_CACHE if k[0] == resolved and k != final_key]
            for stale_key in stale_keys:
                del _COOKIE_CACHE[stale_key]
            _COOKIE_CACHE[final_key] = entries
            _COOKIE_CACHE.move_to_end(final_key)
            while len(_COOKIE_CACHE) > _COOKIE_CACHE_MAX:
                _COOKIE_CACHE.popitem(last=False)

    for name, value, domain, domain_cookie, path, secure, expiry, http_only in entries:
        jar.set_cookie(Cookie(
            version=0, name=name, value=value, port=None, port_specified=False,
            domain=("." if domain_cookie else "") + domain,
            domain_specified=domain_cookie, domain_initial_dot=domain_cookie,
            path=path, path_specified=True, secure=secure,
            expires=expiry, discard=expiry is None, comment=None, comment_url=None,
            rest={"HttpOnly": None} if http_only else {},
        ))
    jar.clear_expired_cookies()
    return jar


def _domain_matches(cookie_domain: str, suffixes: tuple[str, ...]) -> bool:
    host = (cookie_domain or "").strip().lower().lstrip(".")
    if not host:
        return False
    return any(host == s or host.endswith("." + s) for s in suffixes)


def cookies_for_domains(domains: tuple[str, ...], opts: CookieOpts | None = None) -> list[dict]:
    """Load structured cookies ({name, value, domain, path}) matching domain suffixes.

    Supports both Netscape cookiefile and local cookies_from_browser (via yt-dlp).
    """
    opts = opts or current()
    out: list[dict] = []
    seen: set[tuple[str, str, str]] = set()

    def push(name: str, value: str, domain: str, path: str = "/") -> None:
        if not name or not _domain_matches(domain, domains):
            return
        key = (domain.lower(), path or "/", name)
        if key in seen:
            return
        seen.add(key)
        out.append({"name": name, "value": value, "domain": domain, "path": path or "/"})

    if opts.cookiefile:
        try:
            text = Path(opts.cookiefile).read_text(encoding="utf-8", errors="replace")
            for raw in text.splitlines():
                line = raw[len("#HttpOnly_") :] if raw.startswith("#HttpOnly_") else raw
                if not line or line.startswith("#"):
                    continue
                parts = line.split("\t")
                if len(parts) < 7:
                    continue
                push(parts[5], parts[6], parts[0], parts[2])
        except OSError:
            pass

    if not out and opts.cookies_from_browser:
        try:
            from yt_dlp.cookies import extract_cookies_from_browser

            spec = [p if p else None for p in opts.cookies_from_browser.split(":")]
            browser_name = spec[0]
            profile = spec[1] if len(spec) > 1 else None
            keyring = spec[2] if len(spec) > 2 else None
            container = spec[3] if len(spec) > 3 else None
            if browser_name:
                jar = extract_cookies_from_browser(browser_name, profile=profile, keyring=keyring, container=container)
                for c in jar:
                    push(c.name, c.value or "", c.domain or "", c.path or "/")
        except Exception as exc:
            log.info("cookies_from_browser extract skip: %s", str(exc)[:120])

    return out
