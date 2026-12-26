"""Guest share-page parsers for Douyin and Kuaishou. No login cookies required."""

from __future__ import annotations

import asyncio
import copy
from http.cookiejar import Cookie, CookieJar, DefaultCookiePolicy
import json
import html as html_lib
import re
import time
from typing import Any
from urllib.parse import unquote, urljoin, urlsplit, urlunsplit

import anyio
import httpx

from ..config import MOBILE_UA, SHARE_TIMEOUT, UA
from ..cookies import current, httpx_cookie_jar
from ..network import (
    BlockedUrlError,
    ensure_allowed_url,
    ensure_allowed_url_static,
    policy_async_client,
    policy_client,
    validate_and_resolve_url,
)
from ..redaction import redact_exception, redact_text, redact_url
from ..urls import aweme_id_of, expand_share_url, is_douyin, is_kuaishou, photo_id_of
from ..util import hostname_of

ROUTER_RE = re.compile(r"window\._ROUTER_DATA\s*=\s*(.*?)</script>", re.S | re.I)
RENDER_RE = re.compile(
    r'(?:<script[^>]+id=["\']RENDER_DATA["\'][^>]*>|window\.RENDER_DATA\s*=\s*)(.*?)(?:</script>|;?\s*</script>)',
    re.S | re.I,
)
SSR_RE = re.compile(r"window\._SSR_(?:HYDRATED_)?DATA\s*=\s*(.*?)</script>", re.S | re.I)
APOLLO_RE = re.compile(r"window\.__APOLLO_STATE__\s*=\s*(\{.*?\})\s*;", re.S)
INITIAL_RE = re.compile(r"window\.__INITIAL_STATE__\s*=\s*(\{.*?\})\s*;", re.S)
INIT_RE = re.compile(r"window\.INIT_STATE\s*=\s*(\{.*?\})\s*;?\s*</script>", re.S)
VIDEO_SRC_RE = re.compile(r"<video[^>]+src=[\"']([^\"']+)[\"']", re.I)
MEDIA_URL_RE = re.compile(
    r"https?://[^\s\"'<>\\]+?\.(?:mp4|m3u8)(?:\?[^\s\"'<>\\]*)?",
    re.I,
)

IPHONE_UA = (
    "Mozilla/5.0 (iPhone; CPU iPhone OS 17_2 like Mac OS X) "
    "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 "
    "Mobile/15E148 Safari/604.1"
)
DOUYIN_APP_UA = (
    "Mozilla/5.0 (iPhone; CPU iPhone OS 16_6 like Mac OS X) "
    "AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148 "
    "aweme/32.7.0 NetType/WIFI Channel/App Store"
)
ANDROID_UA = (
    "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
)

DOUYIN_HEADER_SETS = (
    {
        "User-Agent": IPHONE_UA,
        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.8",
        "Referer": "https://www.douyin.com/",
    },
    {
        "User-Agent": DOUYIN_APP_UA,
        "Accept": "text/html,application/xhtml+xml",
        "Accept-Language": "zh-CN,zh;q=0.9",
        "Referer": "https://www.iesdouyin.com/",
    },
    {
        "User-Agent": ANDROID_UA,
        "Accept": "text/html,application/xhtml+xml",
        "Accept-Language": "zh-CN,zh;q=0.9",
        "Referer": "https://www.douyin.com/",
    },
)

KUAISHOU_HEADER_SETS = (
    {
        "User-Agent": MOBILE_UA,
    },
    {
        "User-Agent": IPHONE_UA,
        "Accept": "text/html,application/xhtml+xml",
        "Accept-Language": "zh-CN,zh;q=0.9",
        "Referer": "https://www.kuaishou.com/",
    },
    {
        "User-Agent": UA,
        "Accept": "text/html,application/xhtml+xml",
        "Accept-Language": "zh-CN,zh;q=0.9",
        "Referer": "https://v.kuaishou.com/",
    },
)


def _loads(raw: str) -> Any:
    raw = (raw or "").strip().rstrip("; \n\r\t")
    if not raw:
        return None
    if "%" in raw[:80] or (raw.startswith("%") or "%7B" in raw[:12].upper()):
        raw = unquote(raw)
    raw = raw.strip().rstrip("; \n\r\t")
    if not raw.startswith("{") and "{" in raw:
        raw = raw[raw.find("{") :]
    if raw.endswith("</script>"):
        raw = raw[: -len("</script>")].rstrip()
    try:
        return json.loads(raw)
    except json.JSONDecodeError:
        try:
            import json_repair

            return json_repair.loads(raw)
        except Exception:
            return None


def _walk_find(obj: Any, pred, _depth: int = 0) -> Any:
    if _depth > 14:
        return None
    if pred(obj):
        return obj
    if isinstance(obj, dict):
        for v in obj.values():
            found = _walk_find(v, pred, _depth + 1)
            if found is not None:
                return found
    elif isinstance(obj, list):
        for v in obj[:40]:
            found = _walk_find(v, pred, _depth + 1)
            if found is not None:
                return found
    return None


def _target_detail(blobs: list[Any], target_id: str | None, id_keys: tuple[str, ...], detail_keys: set[str], pred) -> dict | None:
    """Prefer the requested item; accept legacy ID-less data only in a unique detail node.

    Recommendation/feed/ad objects and arbitrary play-address fragments are never a fallback.
    """
    exact: list[dict] = []
    legacy: list[dict] = []
    visited = 0

    def walk(obj: Any, path: tuple[str, ...] = (), depth: int = 0, conflicting_parent: bool = False) -> None:
        nonlocal visited
        visited += 1
        if depth > 14 or visited > 2000:
            return
        if isinstance(obj, dict):
            ids = [str(obj[key]) for key in id_keys if obj.get(key) is not None]
            if pred(obj):
                if target_id and ids and all(value == target_id for value in ids):
                    exact.append(obj)
                elif target_id and not ids and not conflicting_parent and path and path[-1] in detail_keys and not any(
                    any(word in part.lower() for word in ("recommend", "related", "feed", "advert")) for part in path
                ):
                    legacy.append(obj)
            for key, value in obj.items():
                conflict = conflicting_parent or bool(target_id and ids and any(value != target_id for value in ids))
                walk(value, (*path, key), depth + 1, conflict)
        elif isinstance(obj, list):
            for value in obj[:40]:
                walk(value, path, depth + 1, conflicting_parent)

    for blob in blobs:
        walk(blob)
    if exact:
        return exact[0]
    return legacy[0] if len(legacy) == 1 else None


def _first_http(value: Any) -> str | None:
    if isinstance(value, str) and value.startswith("http"):
        return value
    if isinstance(value, list):
        for item in value:
            got = _first_http(item)
            if got:
                return got
    if isinstance(value, dict):
        for key in ("url_list", "urlList", "url", "src", "uri"):
            if key in value:
                got = _first_http(value[key])
                if got:
                    return got
    return None


def _dewatermark(url: str) -> str:
    if not url:
        return url
    cleaned = url.replace("playwm", "play").replace("play_wm", "play")
    try:
        parts = urlsplit(cleaned)
        if (parts.hostname or "").lower() == "m.douyin.com" and "/aweme/v1/play" in parts.path.lower():
            cleaned = urlunsplit((parts.scheme or "https", "aweme.snssdk.com", parts.path, parts.query, parts.fragment))
    except ValueError:
        pass
    return cleaned


def _douyin_canonical_id(text: str) -> str | None:
    """An unresolved share page's first link may be a recommendation, not its target."""
    candidates: set[str] = set()
    for tag in re.findall(r"<(?:meta|link)\b[^>]*>", text or "", re.I):
        attrs = dict((key.lower(), html_lib.unescape(value)) for key, _, value in
                     re.findall(r'''([\w:-]+)\s*=\s*(["'])(.*?)\2''', tag, re.S))
        value = None
        if attrs.get("property", attrs.get("name", "")).lower() == "og:url":
            value = attrs.get("content")
        elif attrs.get("rel", "").lower() == "canonical":
            value = attrs.get("href")
        if value and is_douyin(value):
            target = aweme_id_of(value)
            if target:
                candidates.add(target)
    return next(iter(candidates)) if len(candidates) == 1 else None


def _ok(url: str, *, title: str, direct: str, extractor_key: str, platform: str, thumb=None) -> dict:
    ext = "m3u8" if ".m3u8" in direct.lower() else "mp4"
    return {
        "ok": True,
        "title": title or "video",
        "ext": ext,
        "filesize": None,
        "thumbnail": thumb if isinstance(thumb, str) else None,
        "extractor": "share-page",
        "extractor_key": extractor_key,
        "platform": platform,
        "direct_url": direct,
        "needs_merge": ext == "m3u8",
        "page_url": url,
    }


class _Resp:
    def __init__(self, url: str, text: str, status_code: int = 200, headers: httpx.Headers | None = None):
        self.url = url
        self.text = text
        self.status_code = status_code
        self.headers = headers if headers is not None else httpx.Headers()


_ASYNC_LIMITS = httpx.Limits(
    max_connections=32,
    max_keepalive_connections=16,
    keepalive_expiry=30.0,
)
_MAX_REDIRECTS = 10
_MAX_PROBE_CONCURRENCY = 4
_ASYNC_CLIENT: httpx.AsyncClient | None = None
_ASYNC_CLIENT_LOOP: asyncio.AbstractEventLoop | None = None


class _NoStoreCookiePolicy(DefaultCookiePolicy):
    """Prevent the shared share-page client from storing or sending any cookies."""

    def set_ok(self, cookie, request) -> bool:
        return False

    def return_ok(self, cookie, request) -> bool:
        return False


def _get_async_client() -> httpx.AsyncClient:
    global _ASYNC_CLIENT, _ASYNC_CLIENT_LOOP
    loop = asyncio.get_running_loop()
    if _ASYNC_CLIENT is None or _ASYNC_CLIENT.is_closed or _ASYNC_CLIENT_LOOP is not loop:
        _ASYNC_CLIENT = policy_async_client(
            follow_redirects=False,
            limits=_ASYNC_LIMITS,
            cookies=CookieJar(policy=_NoStoreCookiePolicy()),
            trust_env=False,
        )
        _ASYNC_CLIENT_LOOP = loop
    return _ASYNC_CLIENT


async def close_client() -> None:
    """Close the shared async share-page HTTP client."""
    global _ASYNC_CLIENT, _ASYNC_CLIENT_LOOP
    client, _ASYNC_CLIENT, _ASYNC_CLIENT_LOOP = _ASYNC_CLIENT, None, None
    if client is not None and not client.is_closed:
        await client.aclose()


def _clone_cookies(cookies: httpx.Cookies) -> httpx.Cookies:
    policy = getattr(cookies.jar, "_policy", None)
    jar = CookieJar(policy=copy.copy(policy) if policy is not None else None)
    for cookie in cookies.jar:
        jar.set_cookie(copy.copy(cookie))
    return httpx.Cookies(jar)


def _default_port(url: httpx.URL) -> int | None:
    if url.port is not None:
        return url.port
    if url.scheme == "http":
        return 80
    if url.scheme == "https":
        return 443
    return None


def _same_origin(first: httpx.URL, second: httpx.URL) -> bool:
    return (
        first.scheme == second.scheme
        and first.host == second.host
        and _default_port(first) == _default_port(second)
    )


def _resolve_redirect_url(request: httpx.Request, response: httpx.Response) -> httpx.URL:
    location = response.headers["location"]
    next_url = httpx.URL(location)
    if next_url.scheme and not next_url.host:
        next_url = next_url.copy_with(host=request.url.host)
    if next_url.is_relative_url:
        next_url = request.url.join(next_url)
    if request.url.fragment and not next_url.fragment:
        next_url = next_url.copy_with(fragment=request.url.fragment)
    if next_url.scheme not in {"http", "https"}:
        raise ValueError(f"Unsupported redirect scheme: {next_url.scheme}")
    return next_url


def _hop_headers(origin: httpx.URL, target: httpx.URL, merged: dict[str, str], cookies: httpx.Cookies) -> dict[str, str]:
    if _same_origin(origin, target):
        request_headers = dict(merged)
    else:
        allowed = {"accept", "accept-encoding", "accept-language", "range", "user-agent"}
        request_headers = {key: value for key, value in merged.items() if key.lower() in allowed}
    cookie_request = httpx.Request("GET", str(target))
    cookies.set_cookie_header(cookie_request)
    if cookie_header := cookie_request.headers.get("Cookie"):
        request_headers["Cookie"] = cookie_header
    else:
        request_headers.pop("Cookie", None)
    return request_headers


def _fetch_curl_fallback(url: str, merged: dict[str, str], cookies: httpx.Cookies, timeout: float) -> _Resp:
    from curl_cffi import requests as cf
    from curl_cffi.const import CurlOpt

    origin = httpx.URL(url)
    current_url = url
    # Reuse a single curl_cffi Session across redirect hops while pinning each hop's
    # validated IP via CurlOpt.RESOLVE.
    with cf.Session(impersonate="chrome131", trust_env=False) as curl:
        for _ in range(5):
            resolved_ips = validate_and_resolve_url(current_url, require_resolution=True)
            target = httpx.URL(current_url)
            request_headers = _hop_headers(origin, target, merged, cookies)
            port = _default_port(target) or 443
            pinned_ip = resolved_ips[0]
            if ":" in pinned_ip:
                pinned_ip = f"[{pinned_ip}]"
            r = curl.get(
                current_url,
                timeout=timeout,
                allow_redirects=False,
                headers=request_headers,
                curl_options={CurlOpt.RESOLVE: [f"{target.raw_host.decode()}:{port}:{pinned_ip}"]},
            )
            if r.status_code in {301, 302, 303, 307, 308}:
                location = r.headers.get("location")
                if not location:
                    raise RuntimeError("redirect missing Location")
                next_url = urljoin(str(r.url), location)
                ensure_allowed_url(next_url)
                current_url = next_url
                continue
            if r.status_code >= 400:
                raise RuntimeError(f"HTTP {r.status_code}")
            return _Resp(str(r.url), r.text or "", r.status_code)
    raise RuntimeError("too many redirects")


async def _fetch_async(
    url: str,
    headers: dict[str, str],
    timeout: float = 8.0,
    *,
    client: httpx.AsyncClient | None = None,
    cookies: httpx.Cookies | None = None,
) -> httpx.Response | _Resp:
    extras = {"Accept-Encoding": "gzip, deflate"}
    # Caller headers must never override the scoped jar, including curl fallback.
    merged = {**extras, **{key: value for key, value in headers.items() if key.lower() != "cookie"}}
    req_cookies = (
        cookies
        if cookies is not None
        else httpx.Cookies(await anyio.to_thread.run_sync(httpx_cookie_jar, current()))
    )
    http_client = client if client is not None else _get_async_client()
    fetch_deadline = time.monotonic() + max(0.1, timeout)
    last_err: Exception | None = None
    try:
        origin = httpx.URL(url)
        current_url = url
        for _ in range(_MAX_REDIRECTS):
            remain = fetch_deadline - time.monotonic()
            if remain <= 0:
                raise httpx.TimeoutException("share-page fetch timed out")
            target = httpx.URL(current_url)
            request_headers = _hop_headers(origin, target, merged, req_cookies)
            resp = await http_client.get(
                current_url,
                headers=request_headers,
                timeout=remain,
                follow_redirects=False,
            )
            req_cookies.extract_cookies(resp)
            if resp.status_code in {301, 302, 303, 307, 308}:
                if "location" not in resp.headers:
                    raise RuntimeError("redirect missing Location")
                next_url = _resolve_redirect_url(resp.request, resp)
                ensure_allowed_url_static(str(next_url))
                current_url = str(next_url)
                continue
            resp.raise_for_status()
            return resp
        raise RuntimeError("too many redirects")
    except (BlockedUrlError, asyncio.CancelledError):
        raise
    except Exception as exc:
        last_err = exc

    curl_remain = fetch_deadline - time.monotonic()
    if curl_remain <= 0.2:
        raise last_err
    try:
        return await anyio.to_thread.run_sync(
            _fetch_curl_fallback,
            url,
            merged,
            _clone_cookies(req_cookies),
            curl_remain,
        )
    except (BlockedUrlError, asyncio.CancelledError):
        raise
    except Exception as exc:
        raise last_err or exc


def _share_client(*, cookies: httpx.Cookies | None = None, **kwargs) -> httpx.Client:
    scoped = cookies if cookies is not None else httpx.Cookies(httpx_cookie_jar(current()))

    def apply_cookie_scope(request: httpx.Request) -> None:
        # HTTPX rebuilds redirect cookies with its default policy. Reapply the
        # original jar so host-only, path and Secure restrictions survive.
        request.headers.pop("Cookie", None)
        scoped.set_cookie_header(request)

    hooks = dict(kwargs.pop("event_hooks", {}) or {})
    hooks["request"] = [*hooks.get("request", []), apply_cookie_scope]
    return policy_client(cookies=scoped.jar, event_hooks=hooks, **kwargs)


def _fetch(url: str, headers: dict, timeout: float = 8.0, client: httpx.Client | None = None):
    extras = {"Accept-Encoding": "gzip, deflate"}
    # Caller headers must never override the scoped jar, including curl fallback.
    merged = {**extras, **{key: value for key, value in headers.items() if key.lower() != "cookie"}}
    cookies = client.cookies if client is not None else httpx.Cookies(httpx_cookie_jar(current()))
    last_err = None
    try:
        if client is not None:
            resp = client.get(url, headers=merged, timeout=timeout)
            resp.raise_for_status()
            return resp
        with _share_client(follow_redirects=True, timeout=timeout, headers=merged, cookies=cookies) as c:
            resp = c.get(url)
            resp.raise_for_status()
            return resp
    except BlockedUrlError:
        raise
    except Exception as exc:
        last_err = exc
    try:
        from curl_cffi import requests as cf
        from curl_cffi.const import CurlOpt

        origin = httpx.URL(url)
        current_url = url
        for _ in range(5):
            resolved_ips = validate_and_resolve_url(current_url, require_resolution=True)
            cookie_request = httpx.Request("GET", current_url)
            cookies.set_cookie_header(cookie_request)
            target = cookie_request.url
            same_origin = (origin.scheme, origin.host, origin.port) == (target.scheme, target.host, target.port)
            if same_origin:
                request_headers = dict(merged)
            else:
                allowed = {"accept", "accept-encoding", "accept-language", "range", "user-agent"}
                request_headers = {key: value for key, value in merged.items() if key.lower() in allowed}
            if cookie_header := cookie_request.headers.get("Cookie"):
                request_headers["Cookie"] = cookie_header
            port = target.port or (443 if target.scheme == "https" else 80)
            pinned_ip = resolved_ips[0]
            if ":" in pinned_ip:
                pinned_ip = f"[{pinned_ip}]"
            # The validated address must be supplied at connection time. A failure
            # to load or configure libcurl must never fall back to an unpinned call.
            with cf.Session(
                impersonate="chrome131", trust_env=False,
                curl_options={CurlOpt.RESOLVE: [f"{target.raw_host.decode()}:{port}:{pinned_ip}"]},
            ) as curl:
                r = curl.get(current_url, timeout=timeout, allow_redirects=False, headers=request_headers)
            if r.status_code in {301, 302, 303, 307, 308}:
                location = r.headers.get("location")
                if not location:
                    raise RuntimeError("redirect missing Location")
                next_url = urljoin(str(r.url), location)
                ensure_allowed_url(next_url)
                current_url = next_url
                continue
            if r.status_code >= 400:
                raise RuntimeError(f"HTTP {r.status_code}")
            return _Resp(str(r.url), r.text or "", r.status_code)
        raise RuntimeError("too many redirects")
    except BlockedUrlError:
        raise
    except Exception as exc:
        raise last_err or exc


class SharePageEngine:
    name = "share-page"
    stage = 10

    def available(self) -> bool:
        return True

    def version(self) -> str:
        return "share-html"

    def matches(self, url: str) -> bool:
        return is_douyin(url) or is_kuaishou(url)

    def extract(self, url: str) -> dict:
        if is_douyin(url):
            return _extract_douyin(url)
        if is_kuaishou(url):
            return _extract_kuaishou(url)
        return {"ok": False, "error": "share-page 仅处理抖音/快手"}

    async def extract_async(self, url: str) -> dict:
        if is_douyin(url):
            return await _extract_douyin_async(url)
        if is_kuaishou(url):
            return await _extract_kuaishou_async(url)
        return {"ok": False, "error": "share-page 仅处理抖音/快手"}


TTWID_REGISTER_URL = "https://ttwid.bytedance.com/ttwid/union/register/"
TTWID_REGISTER_PAYLOAD = {
    "region": "cn",
    "aid": 6383,
    "needFid": False,
    "service": "www.douyin.com",
    "migrate_info": {"ticket": "", "source": "node"},
    "cbUrlProtocol": "https",
    "union": True,
}
_TTWID_VALUE_RE = re.compile(r"^[^\s;\r\n]+$")
TTWID_CACHE_TTL = 1800.0
_TTWID_CACHE_VALUE: str | None = None
_TTWID_CACHE_EXPIRES: float = 0.0
_TTWID_LOCK: asyncio.Lock | None = None
_TTWID_LOCK_LOOP: asyncio.AbstractEventLoop | None = None


def _get_ttwid_lock() -> asyncio.Lock:
    global _TTWID_LOCK, _TTWID_LOCK_LOOP
    loop = asyncio.get_running_loop()
    if _TTWID_LOCK is None or _TTWID_LOCK_LOOP is not loop:
        _TTWID_LOCK = asyncio.Lock()
        _TTWID_LOCK_LOOP = loop
    return _TTWID_LOCK


def _get_cached_ttwid(now: float | None = None) -> str | None:
    current_time = time.monotonic() if now is None else now
    if _TTWID_CACHE_VALUE and current_time < _TTWID_CACHE_EXPIRES:
        return _TTWID_CACHE_VALUE
    return None


def _set_cached_ttwid(value: str, ttl: float | None = None) -> None:
    global _TTWID_CACHE_VALUE, _TTWID_CACHE_EXPIRES
    if not value or not _TTWID_VALUE_RE.fullmatch(value):
        return
    effective_ttl = TTWID_CACHE_TTL if ttl is None else ttl
    _TTWID_CACHE_VALUE = value
    _TTWID_CACHE_EXPIRES = time.monotonic() + max(0.0, effective_ttl)


def _invalidate_cached_ttwid(expected: str | None = None) -> None:
    global _TTWID_CACHE_VALUE, _TTWID_CACHE_EXPIRES
    if expected is None or _TTWID_CACHE_VALUE == expected:
        _TTWID_CACHE_VALUE = None
        _TTWID_CACHE_EXPIRES = 0.0


def clear_ttwid_cache() -> None:
    """Clear the cached anonymous guest ttwid token."""
    _invalidate_cached_ttwid(None)


def _extract_ttwid_from_set_cookies(values: list[str]) -> str | None:
    for raw in values:
        first = (raw or "").split(";", 1)[0].strip()
        name, sep, value = first.partition("=")
        if sep and name.strip() == "ttwid":
            val = value.strip()
            if val and _TTWID_VALUE_RE.fullmatch(val):
                return val
    return None


def _has_ttwid_for(cookies: httpx.Cookies, url: str) -> bool:
    req = httpx.Request("GET", url)
    cookies.set_cookie_header(req)
    header = req.headers.get("Cookie") or ""
    for part in header.split(";"):
        name, sep, value = part.strip().partition("=")
        if sep and name.strip() == "ttwid" and value.strip():
            return True
    return False


def _set_scoped_ttwid(cookies: httpx.Cookies, value: str, domain: str) -> None:
    cookies.jar.set_cookie(Cookie(
        version=0, name="ttwid", value=value, port=None, port_specified=False,
        domain=domain, domain_specified=True, domain_initial_dot=domain.startswith("."),
        path="/", path_specified=True, secure=True, expires=None, discard=True,
        comment=None, comment_url=None, rest={},
    ))


def _fetch_douyin_ttwid(timeout: float = 4.0) -> str | None:
    try:
        # Anonymous guest token only: never send user cookies to ttwid registration.
        with policy_client(follow_redirects=False, timeout=timeout) as c:
            resp = c.post(
                TTWID_REGISTER_URL,
                json=TTWID_REGISTER_PAYLOAD,
                headers={"User-Agent": IPHONE_UA, "Content-Type": "application/json"},
            )
            if resp.status_code >= 400:
                return None
            return _extract_ttwid_from_set_cookies(resp.headers.get_list("set-cookie"))
    except Exception:
        return None


def _ensure_douyin_ttwid(client: httpx.Client, timeout: float = 4.0) -> None:
    probes = (
        ("https://www.iesdouyin.com/share/video/", ".iesdouyin.com"),
        ("https://m.douyin.com/share/video/", ".douyin.com"),
    )
    missing = [domain for probe_url, domain in probes if not _has_ttwid_for(client.cookies, probe_url)]
    if not missing:
        return
    ttwid = _fetch_douyin_ttwid(timeout=timeout)
    if not ttwid:
        return
    for domain in missing:
        _set_scoped_ttwid(client.cookies, ttwid, domain)


async def _fetch_douyin_ttwid_async(client: httpx.AsyncClient, timeout: float = 4.0) -> str | None:
    try:
        # Anonymous guest token only: never send user cookies to ttwid registration.
        resp = await client.post(
            TTWID_REGISTER_URL,
            json=TTWID_REGISTER_PAYLOAD,
            headers={"User-Agent": IPHONE_UA, "Content-Type": "application/json"},
            follow_redirects=False,
            timeout=timeout,
        )
        if resp.status_code >= 400:
            return None
        return _extract_ttwid_from_set_cookies(resp.headers.get_list("set-cookie"))
    except asyncio.CancelledError:
        raise
    except Exception:
        return None


async def _get_or_fetch_douyin_ttwid_async(
    client: httpx.AsyncClient,
    timeout: float = 4.0,
) -> tuple[str | None, bool]:
    cached = _get_cached_ttwid()
    if cached:
        return cached, True
    async with _get_ttwid_lock():
        cached = _get_cached_ttwid()
        if cached:
            return cached, True
        ttwid = await _fetch_douyin_ttwid_async(client, timeout=timeout)
        if ttwid:
            _set_cached_ttwid(ttwid)
        return ttwid, False


async def _ensure_douyin_ttwid_async(
    client: httpx.AsyncClient,
    cookies: httpx.Cookies,
    timeout: float = 4.0,
) -> tuple[str | None, bool]:
    probes = (
        ("https://www.iesdouyin.com/share/video/", ".iesdouyin.com"),
        ("https://m.douyin.com/share/video/", ".douyin.com"),
    )
    missing = [domain for probe_url, domain in probes if not _has_ttwid_for(cookies, probe_url)]
    if not missing:
        return None, False
    ttwid, from_cache = await _get_or_fetch_douyin_ttwid_async(client, timeout=timeout)
    if not ttwid:
        return None, False
    for domain in missing:
        _set_scoped_ttwid(cookies, ttwid, domain)
    return ttwid, from_cache


async def _probe_wave_async(
    candidates: list[str],
    probe_fn,
    deadline: float,
    max_concurrency: int = _MAX_PROBE_CONCURRENCY,
) -> tuple[dict | None, list[str]]:
    """Probe candidates in a bounded concurrent wave; return first valid result and cancel losers."""
    if not candidates:
        return None, []
    errors: list[str] = []
    queue = iter(candidates)
    pending: set[asyncio.Task] = set()
    winner: dict | None = None

    def _spawn_next() -> bool:
        if deadline - time.monotonic() <= 0.5:
            return False
        try:
            page = next(queue)
        except StopIteration:
            return False
        pending.add(asyncio.create_task(probe_fn(page)))
        return True

    try:
        for _ in range(min(max_concurrency, len(candidates))):
            if not _spawn_next():
                break
        while pending:
            remain = deadline - time.monotonic()
            if remain <= 0.5:
                break
            done, pending = await asyncio.wait(
                pending,
                timeout=remain,
                return_when=asyncio.FIRST_COMPLETED,
            )
            if not done:
                break
            for task in done:
                try:
                    parsed, task_errors = task.result()
                except asyncio.CancelledError:
                    continue
                except Exception as exc:
                    errors.append(redact_exception(exc))
                    continue
                if parsed:
                    winner = parsed
                    break
                errors.extend(task_errors)
            if winner is not None:
                break
            while len(pending) < max_concurrency:
                if not _spawn_next():
                    break
    finally:
        if pending:
            for task in pending:
                if not task.done():
                    task.cancel()
            await asyncio.gather(*pending, return_exceptions=True)
    return winner, errors


async def _extract_douyin_async(url: str) -> dict:
    errors: list[str] = []
    deadline = time.monotonic() + SHARE_TIMEOUT
    aid = aweme_id_of(url)
    pages: list[str] = []

    def add(u: str | None) -> None:
        if u and u not in pages:
            pages.append(u)

    client = _get_async_client()
    base_cookies = httpx.Cookies(await anyio.to_thread.run_sync(httpx_cookie_jar, current()))
    guest_ttwid, ttwid_from_cache = await _ensure_douyin_ttwid_async(
        client,
        base_cookies,
        timeout=min(4.0, max(1.0, deadline - time.monotonic())),
    )

    if not aid:
        try:
            remain = max(2.0, min(6.0, deadline - time.monotonic()))
            resp = await _fetch_async(
                url,
                DOUYIN_HEADER_SETS[0],
                timeout=remain,
                client=client,
                cookies=base_cookies,
            )
            aid = aweme_id_of(str(resp.url)) or _douyin_canonical_id(resp.text)
            add(str(resp.url))
            page = f"https://www.douyin.com/video/{aid}" if aid else str(resp.url)
            parsed = _parse_douyin_html(page, resp.text)
            if parsed:
                parsed["resolved_url"] = page
                return parsed
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            errors.append(f"短链展开失败: {redact_exception(exc)}")

    if aid:
        add(f"https://www.iesdouyin.com/share/video/{aid}/")
        add(f"https://m.douyin.com/share/video/{aid}")
        add(f"https://www.iesdouyin.com/share/note/{aid}")
        add(f"https://www.douyin.com/video/{aid}")
    else:
        add(url)

    valid_pages = [
        page for page in pages
        if is_douyin(page) or hostname_of(page) == "iesdouyin.com" or hostname_of(page).endswith(".iesdouyin.com")
    ]

    async def probe_page(
        page: str,
        headers: dict[str, str],
    ) -> tuple[dict | None, list[str]]:
        local_errors: list[str] = []
        remain = deadline - time.monotonic()
        if remain <= 0.5:
            return None, local_errors
        task_cookies = _clone_cookies(base_cookies)
        had_ttwid = _has_ttwid_for(task_cookies, page)
        active_guest_ttwid = guest_ttwid
        try:
            resp = await _fetch_async(
                page,
                headers,
                timeout=min(5.0, remain),
                client=client,
                cookies=task_cookies,
            )
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            local_errors.append(f"{redact_url(page)}: {redact_exception(exc)}")
            return None, local_errors

        new_ttwid = (
            _extract_ttwid_from_set_cookies(resp.headers.get_list("set-cookie"))
            if hasattr(resp, "headers")
            else None
        )
        if new_ttwid and active_guest_ttwid and new_ttwid != active_guest_ttwid:
            _invalidate_cached_ttwid(active_guest_ttwid)

        target = f"https://www.douyin.com/video/{aid}" if aid else str(resp.url)
        parsed = _parse_douyin_html(target, resp.text)
        if parsed:
            parsed["resolved_url"] = target
            return parsed, local_errors

        # Unhydrated shell: invalidate any cached guest ttwid we used.
        if active_guest_ttwid:
            _invalidate_cached_ttwid(active_guest_ttwid)

        # Retry once if the share page itself set ttwid (either when registration
        # failed or when replacing a stale guest token).
        should_retry_set_cookie = (
            (not had_ttwid and _has_ttwid_for(task_cookies, page))
            or bool(new_ttwid and active_guest_ttwid and new_ttwid != active_guest_ttwid)
        )
        if should_retry_set_cookie:
            retry_remain = deadline - time.monotonic()
            if retry_remain > 1.0:
                try:
                    resp = await _fetch_async(
                        page,
                        headers,
                        timeout=min(5.0, retry_remain),
                        client=client,
                        cookies=task_cookies,
                    )
                    retry_ttwid = (
                        _extract_ttwid_from_set_cookies(resp.headers.get_list("set-cookie"))
                        if hasattr(resp, "headers")
                        else None
                    )
                    if retry_ttwid and active_guest_ttwid and retry_ttwid != active_guest_ttwid:
                        _invalidate_cached_ttwid(active_guest_ttwid)
                    parsed = _parse_douyin_html(target, resp.text)
                    if parsed:
                        parsed["resolved_url"] = target
                        return parsed, local_errors
                except asyncio.CancelledError:
                    raise
                except Exception as exc:
                    local_errors.append(f"{redact_url(page)}: {redact_exception(exc)}")
                    return None, local_errors

        local_errors.append(f"{redact_url(page)}: HTML 无 play_addr")
        return None, local_errors

    if valid_pages:
        # Probe the primary share candidate first on the happy path to avoid unnecessary traffic.
        primary, primary_errors = await probe_page(valid_pages[0], DOUYIN_HEADER_SETS[0])
        if primary:
            return primary
        errors.extend(primary_errors)

        for idx, headers in enumerate(DOUYIN_HEADER_SETS):
            if deadline - time.monotonic() <= 0.5:
                break
            if idx == 1 and ttwid_from_cache and guest_ttwid:
                refresh_remain = deadline - time.monotonic()
                if refresh_remain > 1.5:
                    fresh, _ = await _get_or_fetch_douyin_ttwid_async(
                        client,
                        timeout=min(4.0, refresh_remain - 0.5),
                    )
                    if fresh and fresh != guest_ttwid:
                        guest_ttwid = fresh
                        ttwid_from_cache = False
                        for domain in (".iesdouyin.com", ".douyin.com"):
                            _set_scoped_ttwid(base_cookies, fresh, domain)
            wave_pages = valid_pages[1:] if idx == 0 else valid_pages
            if not wave_pages:
                continue
            winner, wave_errors = await _probe_wave_async(
                wave_pages,
                lambda p, h=headers: probe_page(p, h),
                deadline=deadline,
                max_concurrency=_MAX_PROBE_CONCURRENCY,
            )
            if winner:
                return winner
            errors.extend(wave_errors)

    err = redact_text("；".join(dict.fromkeys(errors)), max_len=240) or "iesdouyin 分享页未嵌入视频 JSON"
    return {"ok": False, "error": err, "resolved_url": f"https://www.douyin.com/video/{aid}" if aid else url}


def _extract_douyin(url: str) -> dict:
    errors: list[str] = []
    deadline = time.monotonic() + SHARE_TIMEOUT
    aid = aweme_id_of(url)
    pages: list[str] = []

    def add(u: str | None) -> None:
        if u and u not in pages:
            pages.append(u)

    with _share_client(follow_redirects=True) as client:
        # Douyin share pages omit videoInfoRes from window._ROUTER_DATA unless a
        # ttwid cookie is present. Register an anonymous guest ttwid up front.
        _ensure_douyin_ttwid(client, timeout=min(4.0, max(1.0, deadline - time.monotonic())))
        if not aid:
            try:
                remain = max(2.0, min(6.0, deadline - time.monotonic()))
                resp = _fetch(url, DOUYIN_HEADER_SETS[0], timeout=remain, client=client)
                aid = aweme_id_of(str(resp.url)) or _douyin_canonical_id(resp.text)
                add(str(resp.url))
                page = f"https://www.douyin.com/video/{aid}" if aid else str(resp.url)
                parsed = _parse_douyin_html(page, resp.text)
                if parsed:
                    parsed["resolved_url"] = page
                    return parsed
            except Exception as exc:
                errors.append(f"短链展开失败: {redact_exception(exc)}")
        if aid:
            add(f"https://www.iesdouyin.com/share/video/{aid}/")
            add(f"https://m.douyin.com/share/video/{aid}")
            add(f"https://www.iesdouyin.com/share/note/{aid}")
            add(f"https://www.douyin.com/video/{aid}")
        else:
            add(url)

        for headers in DOUYIN_HEADER_SETS:
            for page in pages:
                remain = deadline - time.monotonic()
                if remain <= 0.5:
                    break
                host = hostname_of(page)
                if not is_douyin(page) and not (host == "iesdouyin.com" or host.endswith(".iesdouyin.com")):
                    continue
                had_ttwid = _has_ttwid_for(client.cookies, page)
                try:
                    resp = _fetch(page, headers, timeout=min(5.0, remain), client=client)
                except Exception as exc:
                    errors.append(f"{redact_url(page)}: {redact_exception(exc)}")
                    continue
                target = f"https://www.douyin.com/video/{aid}" if aid else str(resp.url)
                parsed = _parse_douyin_html(target, resp.text)
                if parsed:
                    parsed["resolved_url"] = target
                    return parsed
                # Fallback if ttwid registration failed but the share page itself set ttwid:
                # retry once immediately so SSR hydrates videoInfoRes.
                if not had_ttwid and _has_ttwid_for(client.cookies, page):
                    retry_remain = deadline - time.monotonic()
                    if retry_remain > 1.0:
                        try:
                            resp = _fetch(page, headers, timeout=min(5.0, retry_remain), client=client)
                            parsed = _parse_douyin_html(target, resp.text)
                            if parsed:
                                parsed["resolved_url"] = target
                                return parsed
                        except Exception as exc:
                            errors.append(f"{redact_url(page)}: {redact_exception(exc)}")
                            continue
                errors.append(f"{redact_url(page)}: HTML 无 play_addr")
            if time.monotonic() >= deadline - 0.5:
                break
    err = redact_text("；".join(dict.fromkeys(errors)), max_len=240) or "iesdouyin 分享页未嵌入视频 JSON"
    return {"ok": False, "error": err, "resolved_url": f"https://www.douyin.com/video/{aid}" if aid else url}


def _parse_douyin_html(page: str, text: str) -> dict | None:
    blobs: list[Any] = []
    for cre in (ROUTER_RE, RENDER_RE, SSR_RE):
        m = cre.search(text or "")
        if not m:
            continue
        data = _loads(m.group(1))
        if data:
            blobs.append(data)
    item = _target_detail(
        blobs, aweme_id_of(page), ("aweme_id", "awemeId", "id"),
        {"item_list", "aweme_detail", "awemeDetail", "itemStruct"},
        lambda o: isinstance(o.get("video"), dict) or bool(o.get("images")),
    )
    if not isinstance(item, dict):
        return None
    video = item.get("video") or {}
    play = video.get("play_addr") or video.get("playAddr") or video.get("download_addr") or {}
    url_list = []
    if isinstance(play, dict):
        url_list = play.get("url_list") or play.get("urlList") or []
        uri = play.get("uri")
    else:
        uri = None
        if isinstance(play, str):
            url_list = [play]
    direct = None
    if url_list:
        direct = _dewatermark(_first_http(url_list) or "")
    if not direct and isinstance(video.get("bit_rate"), list):
        best_score = (-1, -1)
        for br in video["bit_rate"]:
            if not isinstance(br, dict):
                continue
            br_play = br.get("play_addr") or br.get("playAddr") or {}
            cand = _first_http(br_play.get("url_list") or br_play.get("urlList")) if isinstance(br_play, dict) else None
            if not cand:
                continue
            is_h264 = 1 if br.get("is_h265", 0) == 0 else 0
            try:
                rate = int(br.get("bit_rate") or 0)
            except Exception:
                rate = 0
            if (is_h264, rate) > best_score:
                best_score = (is_h264, rate)
                direct = _dewatermark(cand)
    if not direct and uri:
        if str(uri).startswith("http"):
            direct = _dewatermark(str(uri))
        else:
            direct = f"https://www.iesdouyin.com/aweme/v1/play/?video_id={uri}&ratio=1080p&line=0"
    if not direct:
        return None
    title = item.get("desc") or item.get("preview_title") or item.get("caption") or "douyin"
    cover = None
    cov = video.get("cover") or video.get("origin_cover") or {}
    if isinstance(cov, dict):
        cover = _first_http(cov.get("url_list") or cov)
    return _ok(page, title=str(title), direct=direct, extractor_key="DouyinShare", platform="抖音", thumb=cover)


def _extract_kuaishou(url: str) -> dict:
    errors: list[str] = []
    deadline = time.monotonic() + SHARE_TIMEOUT
    pid = photo_id_of(url)
    expanded = url
    if not pid:
        expanded = expand_share_url(url)
        pid = photo_id_of(expanded) or photo_id_of(url)

    pages: list[str] = []

    def add(u: str | None) -> None:
        if u and u not in pages:
            pages.append(u)

    with _share_client(follow_redirects=True) as client:
        if not pid and time.monotonic() < deadline - 1.0:
            try:
                resp = _fetch(url, KUAISHOU_HEADER_SETS[0], timeout=min(6.0, deadline - time.monotonic()), client=client)
                pid = photo_id_of(str(resp.url))
                target = f"https://www.kuaishou.com/short-video/{pid}" if pid else str(resp.url)
                parsed = _parse_kuaishou_html(target, resp.text)
                if parsed:
                    parsed["resolved_url"] = target
                    return parsed
                add(str(resp.url))
            except Exception as exc:
                errors.append(f"短链展开失败: {redact_exception(exc)}")
        if pid:
            # Prefer mobile share endpoints first: they embed INIT_STATE with playable mainMvUrls MP4.
            add(f"https://v.m.chenzhongtech.com/fw/photo/{pid}")
            add(f"https://m.gifshow.com/fw/photo/{pid}")
            add(f"https://www.kuaishou.com/short-video/{pid}")
        add(expanded)
        add(url)

        for headers in KUAISHOU_HEADER_SETS:
            for page in pages:
                remain = deadline - time.monotonic()
                if remain <= 0.5:
                    break
                try:
                    resp = _fetch(page, headers, timeout=min(6.0, remain), client=client)
                except Exception as exc:
                    errors.append(f"{redact_url(page)}: {redact_exception(exc)}")
                    continue
                target = f"https://www.kuaishou.com/short-video/{pid}" if pid else str(resp.url)
                parsed = _parse_kuaishou_html(target, resp.text)
                if parsed:
                    parsed["resolved_url"] = target
                    return parsed
                errors.append(f"{redact_url(page)}: 无 CDN 地址")
            if time.monotonic() >= deadline - 0.5:
                break
    err = redact_text("；".join(dict.fromkeys(errors)), max_len=240) or "快手分享页未找到播放地址"
    return {"ok": False, "error": err, "resolved_url": f"https://www.kuaishou.com/short-video/{pid}" if pid else expanded}


async def _extract_kuaishou_async(url: str) -> dict:
    errors: list[str] = []
    deadline = time.monotonic() + SHARE_TIMEOUT
    pid = photo_id_of(url)
    expanded = url
    if not pid:
        expanded = await anyio.to_thread.run_sync(expand_share_url, url)
        pid = photo_id_of(expanded) or photo_id_of(url)

    pages: list[str] = []

    def add(u: str | None) -> None:
        if u and u not in pages:
            pages.append(u)

    client = _get_async_client()
    base_cookies = httpx.Cookies(await anyio.to_thread.run_sync(httpx_cookie_jar, current()))

    if not pid and time.monotonic() < deadline - 1.0:
        try:
            resp = await _fetch_async(
                url,
                KUAISHOU_HEADER_SETS[0],
                timeout=min(6.0, deadline - time.monotonic()),
                client=client,
                cookies=base_cookies,
            )
            pid = photo_id_of(str(resp.url))
            target = f"https://www.kuaishou.com/short-video/{pid}" if pid else str(resp.url)
            parsed = _parse_kuaishou_html(target, resp.text)
            if parsed:
                parsed["resolved_url"] = target
                return parsed
            add(str(resp.url))
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            errors.append(f"短链展开失败: {redact_exception(exc)}")

    if pid:
        # Prefer mobile share endpoints first: they embed INIT_STATE with playable mainMvUrls MP4.
        add(f"https://v.m.chenzhongtech.com/fw/photo/{pid}")
        add(f"https://m.gifshow.com/fw/photo/{pid}")
        add(f"https://www.kuaishou.com/short-video/{pid}")
    add(expanded)
    add(url)

    async def probe_page(page: str, headers: dict[str, str]) -> tuple[dict | None, list[str]]:
        local_errors: list[str] = []
        remain = deadline - time.monotonic()
        if remain <= 0.5:
            return None, local_errors
        task_cookies = _clone_cookies(base_cookies)
        try:
            resp = await _fetch_async(
                page,
                headers,
                timeout=min(6.0, remain),
                client=client,
                cookies=task_cookies,
            )
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            local_errors.append(f"{redact_url(page)}: {redact_exception(exc)}")
            return None, local_errors
        target = f"https://www.kuaishou.com/short-video/{pid}" if pid else str(resp.url)
        parsed = _parse_kuaishou_html(target, resp.text)
        if parsed:
            parsed["resolved_url"] = target
            return parsed, local_errors
        local_errors.append(f"{redact_url(page)}: 无 CDN 地址")
        return None, local_errors

    if pages:
        primary, primary_errors = await probe_page(pages[0], KUAISHOU_HEADER_SETS[0])
        if primary:
            return primary
        errors.extend(primary_errors)

        for idx, headers in enumerate(KUAISHOU_HEADER_SETS):
            if deadline - time.monotonic() <= 0.5:
                break
            wave_pages = pages[1:] if idx == 0 else pages
            if not wave_pages:
                continue
            winner, wave_errors = await _probe_wave_async(
                wave_pages,
                lambda p, h=headers: probe_page(p, h),
                deadline=deadline,
                max_concurrency=_MAX_PROBE_CONCURRENCY,
            )
            if winner:
                return winner
            errors.extend(wave_errors)

    err = redact_text("；".join(dict.fromkeys(errors)), max_len=240) or "快手分享页未找到播放地址"
    return {"ok": False, "error": err, "resolved_url": f"https://www.kuaishou.com/short-video/{pid}" if pid else expanded}


def _adaptation_media_role(obj: dict) -> str | None:
    ctype = str(obj.get("contentType") or obj.get("content_type") or "").strip().lower()
    mtype = str(obj.get("mimeType") or obj.get("mime_type") or "").strip().lower()
    if ctype == "audio" or mtype.startswith("audio/"):
        return "audio"
    if ctype == "video" or mtype.startswith("video/"):
        return "video"
    return None


def _url_from_adaptation_sets(sets: Any) -> str | None:
    if not isinstance(sets, list):
        return None
    best_url = None
    best_bitrate = -1
    for aset in sets:
        if not isinstance(aset, dict):
            continue
        if _adaptation_media_role(aset) == "audio":
            return None
        for rep in aset.get("representation") or []:
            if not isinstance(rep, dict):
                continue
            if _adaptation_media_role(rep) == "audio":
                return None
            u = rep.get("url")
            if not isinstance(u, str) or not u.startswith("http"):
                continue
            bitrate = rep.get("maxBitrate") or rep.get("avgBitrate") or 0
            try:
                bitrate = int(bitrate)
            except Exception:
                bitrate = 0
            if bitrate >= best_bitrate:
                best_url = u
                best_bitrate = bitrate
    return best_url


def _parse_kuaishou_html(page: str, text: str) -> dict | None:
    text = text or ""
    blobs: list[Any] = []
    for cre in (APOLLO_RE, INITIAL_RE, INIT_RE):
        m = cre.search(text)
        if not m:
            continue
        data = _loads(m.group(1))
        if data:
            blobs.append(data)

    photo = _target_detail(
        blobs, photo_id_of(page), ("photoId", "photo_id", "id"),
        {"photo", "photoDetail", "videoDetailPhoto"},
        lambda o: bool(o.get("__typename") == "VisionVideoDetailPhoto" or o.get("mainMvUrls")
                       or o.get("photoUrl") or o.get("photoH265Url") or o.get("videoResource")),
    )
    title = "kuaishou"
    cover = None
    direct = None
    if isinstance(photo, dict):
        title = photo.get("caption") or photo.get("title") or title
        cover = (
            photo.get("coverUrl")
            or photo.get("poster")
            or _first_http(photo.get("coverUrls") or photo.get("webpCoverUrls"))
        )
        direct = (
            _first_http(photo.get("mainMvUrls"))
            or photo.get("photoUrl")
            or photo.get("photoH265Url")
        )
        if not direct:
            manifest = photo.get("manifest") or {}
            if isinstance(manifest, dict):
                direct = _url_from_adaptation_sets(manifest.get("adaptationSet"))
        if not direct:
            vr = photo.get("videoResource") or {}
            j = (vr.get("json") if isinstance(vr, dict) else None) or {}
            for codec in ("h264", "hevc"):
                if isinstance(j, dict):
                    direct = _url_from_adaptation_sets((j.get(codec) or {}).get("adaptationSet"))
                if direct:
                    break

    if not direct:
        return None
    if not title or title == "kuaishou":
        tm = re.search(r"<title>([^<]+)</title>", text, re.I)
        if tm:
            title = tm.group(1).replace(" - 快手", "").strip() or title
    return _ok(page, title=str(title), direct=direct, extractor_key="KuaishouShare", platform="快手", thumb=cover)


def _media_urls(text: str) -> list[str]:
    blob = (text or "").replace("\\u002F", "/").replace("\\/", "/")
    found: list[str] = []
    for raw in MEDIA_URL_RE.findall(blob):
        url = raw.replace("&amp;", "&")
        if url not in found and "http" in url:
            found.append(url)
    # Prefer direct playable CDN MP4s over encrypted/remux HLS placeholders (which often 403).
    def _score(u: str) -> tuple[int, int, int]:
        low = u.lower()
        is_enc_remux = 1 if ("realtime_remux" in low or "/enc_" in low) else 0
        is_m3u8 = 1 if ".m3u8" in low else 0
        is_ks = 0 if any(h in low for h in ("kwimgs", "yximgs", "kwaicdn", "gifshow", "oskwai")) else 1
        return (is_enc_remux, is_ks, is_m3u8)

    return sorted(found, key=_score)
