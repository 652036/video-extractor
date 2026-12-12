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
from .redaction import redact_exception, redact_text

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
            log.warning("VIDEO_EXTRACTOR_COOKIES path missing or unreadable")
            path = None
        browser = COOKIES_FROM_BROWSER
        if browser:
            err = validate_browser(browser)
            if err:
                log.warning("ignore COOKIES_FROM_BROWSER: %s", redact_text(err, max_len=120))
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


_COOKIE_CACHE_MAX = 64
_COOKIE_CACHE_LOCK = threading.Lock()
_ParsedCookie = tuple[str, str, str, bool, str, bool, int | None, bool]
_CookieFingerprint = tuple[int, int, int, int, int]
_COOKIE_CACHE: OrderedDict[str, tuple[_CookieFingerprint, tuple[_ParsedCookie, ...]]] = OrderedDict()


def _cookie_fingerprint(stat: os.stat_result) -> _CookieFingerprint:
    return stat.st_dev, stat.st_ino, stat.st_ctime_ns, stat.st_mtime_ns, stat.st_size


def _strict_cookie_jar() -> CookieJar:
    return CookieJar(policy=DefaultCookiePolicy(
        strict_ns_domain=DefaultCookiePolicy.DomainStrictNonDomain,
    ))


def _is_http_only(cookie: Cookie) -> bool:
    rest = getattr(cookie, "_rest", None) or {}
    return any(str(k).lower() == "httponly" for k in rest)


def _clone_cookie(cookie: Cookie) -> Cookie | None:
    name = (cookie.name or "").strip()
    raw_domain = (cookie.domain or "").strip().lower()
    host = raw_domain.lstrip(".")
    path = cookie.path or "/"
    if not name or not host or not path.startswith("/"):
        return None
    domain_cookie = bool(cookie.domain_specified and raw_domain.startswith("."))
    expires = cookie.expires
    return Cookie(
        version=0,
        name=name,
        value=cookie.value or "",
        port=None,
        port_specified=False,
        domain=("." if domain_cookie else "") + host,
        domain_specified=domain_cookie,
        domain_initial_dot=domain_cookie,
        path=path,
        path_specified=True,
        secure=bool(cookie.secure),
        expires=expires,
        discard=expires is None,
        comment=None,
        comment_url=None,
        rest={"HttpOnly": None} if _is_http_only(cookie) else {},
    )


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


def httpx_cookie_jar(
    opts: CookieOpts | None = None,
    domains: tuple[str, ...] | None = None,
) -> CookieJar:
    """Load file cookies with their scope intact; browser extraction stays yt-dlp-only."""
    jar = _strict_cookie_jar()
    opts = opts or current()
    if not opts.cookiefile:
        return jar
    try:
        resolved = str(Path(opts.cookiefile).resolve())
        with open(resolved, "rb") as cookie_file:
            fingerprint = _cookie_fingerprint(os.fstat(cookie_file.fileno()))
            with _COOKIE_CACHE_LOCK:
                cached = _COOKIE_CACHE.get(resolved)
                if cached is not None and cached[0] == fingerprint:
                    _COOKIE_CACHE.move_to_end(resolved)
                    entries = cached[1]
                else:
                    entries = None
            if entries is None:
                data = cookie_file.read(MAX_COOKIE_FILE_BYTES + 1)
                stable = fingerprint == _cookie_fingerprint(os.fstat(cookie_file.fileno()))
    except OSError:
        return jar

    if entries is None:
        if not stable:
            return jar
        entries = _parse_netscape_cookies(data)
        with _COOKIE_CACHE_LOCK:
            _COOKIE_CACHE[resolved] = (fingerprint, entries)
            _COOKIE_CACHE.move_to_end(resolved)
            while len(_COOKIE_CACHE) > _COOKIE_CACHE_MAX:
                _COOKIE_CACHE.popitem(last=False)

    for name, value, domain, domain_cookie, path, secure, expiry, http_only in entries:
        if domains is not None and not _domain_matches(domain, domains):
            continue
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


def cookie_jar_for_domains(domains: tuple[str, ...], opts: CookieOpts | None = None) -> CookieJar:
    """Load a domain-filtered strict CookieJar from Netscape file or local browser."""
    opts = opts or current()
    jar = _strict_cookie_jar()

    if opts.cookiefile:
        try:
            jar = httpx_cookie_jar(opts, domains=domains)
        except ValueError as exc:
            log.warning("ignore invalid cookiefile: %s", redact_exception(exc))
            jar = _strict_cookie_jar()

    if len(jar) == 0 and opts.cookies_from_browser:
        try:
            from yt_dlp.cookies import extract_cookies_from_browser

            spec = [p if p else None for p in opts.cookies_from_browser.split(":")]
            browser_name = spec[0]
            profile = spec[1] if len(spec) > 1 else None
            keyring = spec[2] if len(spec) > 2 else None
            container = spec[3] if len(spec) > 3 else None
            if browser_name:
                browser_jar = extract_cookies_from_browser(
                    browser_name, profile=profile, keyring=keyring, container=container,
                )
                browser_jar.clear_expired_cookies()
                for c in browser_jar:
                    if c.is_expired() or not _domain_matches(c.domain or "", domains):
                        continue
                    cloned = _clone_cookie(c)
                    if cloned is not None:
                        jar.set_cookie(cloned)
                jar.clear_expired_cookies()
        except Exception as exc:
            log.info("cookies_from_browser extract skip: %s", redact_exception(exc))

    return jar


def cookie_jar_to_dicts(jar: CookieJar) -> list[dict]:
    """Serialize non-expired CookieJar entries while preserving scope and security flags."""
    jar.clear_expired_cookies()
    out: list[dict] = []
    seen: set[tuple[str, str, str]] = set()
    for c in jar:
        if c.is_expired():
            continue
        raw_domain = (c.domain or "").strip().lower()
        host = raw_domain.lstrip(".")
        path = c.path or "/"
        if not c.name or not host or not path.startswith("/"):
            continue
        host_only = not (c.domain_specified and raw_domain.startswith("."))
        domain = host if host_only else f".{host}"
        key = (domain, path, c.name)
        if key in seen:
            continue
        seen.add(key)
        out.append({
            "name": c.name,
            "value": c.value or "",
            "domain": domain,
            "path": path,
            "hostOnly": host_only,
            "secure": bool(c.secure),
            "httpOnly": _is_http_only(c),
            "expires": c.expires,
        })
    return out


def cookies_for_domains(domains: tuple[str, ...], opts: CookieOpts | None = None) -> list[dict]:
    """Load structured cookies matching domain suffixes with security metadata intact.

    Supports both Netscape cookiefile and local cookies_from_browser (via yt-dlp).
    """
    return cookie_jar_to_dicts(cookie_jar_for_domains(domains, opts))
