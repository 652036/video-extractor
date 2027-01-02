"""Shared outbound URL policy for HTTP and browser request boundaries."""

from __future__ import annotations

import asyncio
from collections.abc import Awaitable, Callable, Iterable, Mapping
from contextlib import asynccontextmanager, nullcontext
import inspect
import ipaddress
import logging
import socket
from typing import Any
from urllib.parse import urlsplit

import anyio
import httpcore
import httpx

from .util import is_blocked

log = logging.getLogger("video_extractor")

_PW_ROUTE_TIMEOUT = 15.0
_PW_MAX_REDIRECTS = 5
_PW_MAX_RESPONSE_BYTES = 16 * 1024 * 1024
_PW_DEFAULT_BLOCKED_RESOURCE_TYPES: frozenset[str] = frozenset({
    "image",
    "stylesheet",
    "font",
})
_PW_RESOURCE_MAX_BYTES: dict[str, int] = {
    "document": 4 * 1024 * 1024,
    "script": 4 * 1024 * 1024,
    "xhr": 4 * 1024 * 1024,
    "fetch": 4 * 1024 * 1024,
    "media": 512 * 1024,
}
_PW_DEFAULT_RESOURCE_MAX_BYTES = 2 * 1024 * 1024
_HOP_BY_HOP_REQUEST_HEADERS = frozenset({
    "host",
    "content-length",
    "connection",
    "keep-alive",
    "proxy-connection",
    "transfer-encoding",
    "upgrade",
    "te",
    "accept-encoding",
})
_HOP_BY_HOP_RESPONSE_HEADERS = frozenset({
    "content-encoding",
    "content-length",
    "transfer-encoding",
    "connection",
    "keep-alive",
    "proxy-connection",
    "upgrade",
    "te",
})

_TRANSPORT_KWARGS = (
    "verify",
    "cert",
    "http1",
    "http2",
    "limits",
    "trust_env",
    "local_address",
    "retries",
)


class BlockedUrlError(ValueError):
    """Raised before an outbound request can contact a policy-blocked URL."""


def _is_public_ip(raw: str) -> bool:
    """Return True only for globally routable unicast IP addresses."""
    cleaned = raw.strip()
    if cleaned.startswith("[") and cleaned.endswith("]"):
        cleaned = cleaned[1:-1]
    cleaned = cleaned.split("%", 1)[0]
    ip = ipaddress.ip_address(cleaned)
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
        ip = ip.ipv4_mapped
    return (
        ip.is_global
        and not ip.is_private
        and not ip.is_loopback
        and not ip.is_link_local
        and not ip.is_multicast
        and not ip.is_reserved
        and not ip.is_unspecified
    )


def _validate_static_host(host: str) -> tuple[str, str | None]:
    """Validate hostname/IP literal without DNS resolution; return (normalized_host, ip_literal_or_none)."""
    normalized = (host or "").strip().lower().rstrip(".")
    if normalized.startswith("[") and normalized.endswith("]"):
        normalized = normalized[1:-1]
    if not normalized or normalized == "localhost" or normalized.endswith(".localhost"):
        raise BlockedUrlError(f"不允许访问内网或本地地址：{host}")

    # Direct IP literal check (handles IPv4, IPv6, and IPv4-mapped IPv6).
    try:
        ip_literal = ipaddress.ip_address(normalized.split("%", 1)[0])
    except ValueError:
        ip_literal = None
    if ip_literal is not None:
        if not _is_public_ip(normalized):
            raise BlockedUrlError(f"不允许访问内网或保留地址：{host}")
        return normalized, str(ip_literal)
    return normalized, None


def resolve_allowed_ips(host: str, port: int, *, require_resolution: bool = False) -> list[str]:
    """Resolve *host* and ensure every address is globally routable.

    When *require_resolution* is False (pre-flight URL validation), DNS lookup
    failures return an empty list so offline synthetic-domain tests with mock
    transports keep working; actual TCP connections always pass
    ``require_resolution=True``.
    """
    normalized, ip_literal = _validate_static_host(host)
    if ip_literal is not None:
        return [ip_literal]

    try:
        infos = socket.getaddrinfo(normalized, port, type=socket.SOCK_STREAM)
    except OSError:
        if require_resolution:
            raise
        return []

    resolved: list[str] = []
    seen: set[str] = set()
    for _, _, _, _, sockaddr in infos:
        ip_str = str(sockaddr[0])
        if ip_str in seen:
            continue
        seen.add(ip_str)
        if not _is_public_ip(ip_str):
            raise BlockedUrlError(f"不允许访问内网或保留地址：{host}")
        resolved.append(ip_str)

    if require_resolution and not resolved:
        raise BlockedUrlError(f"无法解析目标地址：{host}")
    return resolved


def _validate_url_static(url: str) -> tuple[str, int, str | None]:
    """Validate URL scheme, credentials, host, blocklist, localhost, and IP literals without DNS."""
    if not isinstance(url, str) or not url.strip():
        raise BlockedUrlError("无效的链接")
    candidate = url.strip()
    try:
        parsed = urlsplit(candidate)
        port = parsed.port
    except ValueError as exc:
        raise BlockedUrlError("无效的链接格式") from exc

    scheme = (parsed.scheme or "").lower()
    if scheme not in {"http", "https"}:
        raise BlockedUrlError(f"仅支持 HTTP(S) 链接：{scheme or 'unknown'}")
    if parsed.username is not None or parsed.password is not None:
        raise BlockedUrlError("不允许包含凭据的链接")
    hostname = parsed.hostname
    if not hostname:
        raise BlockedUrlError("链接缺少有效主机名")

    blocked = is_blocked(candidate)
    if blocked:
        raise BlockedUrlError(f"不支持会员/DRM 平台：{blocked}")

    normalized, ip_literal = _validate_static_host(hostname)
    effective_port = port if port is not None else (443 if scheme == "https" else 80)
    return normalized, effective_port, ip_literal


def ensure_allowed_url_static(url: str) -> None:
    """Validate URL policy checks that do not require DNS resolution."""
    _validate_url_static(url)


def validate_and_resolve_url(url: str, *, require_resolution: bool = False) -> list[str]:
    """Validate URL scheme, authority, blocklist, and resolved IPs; return resolved public IPs."""
    hostname, effective_port, ip_literal = _validate_url_static(url)
    if ip_literal is not None:
        return [ip_literal]
    try:
        return resolve_allowed_ips(hostname, effective_port, require_resolution=require_resolution)
    except OSError as exc:
        raise BlockedUrlError(f"无法解析目标地址：{hostname}") from exc


def ensure_allowed_url(url: str) -> None:
    validate_and_resolve_url(url)


class _PinnedSyncBackend(httpcore.SyncBackend):
    """Resolve and validate target IPs at connect time, then connect directly to a validated IP."""

    def connect_tcp(
        self,
        host: str,
        port: int,
        timeout: float | None = None,
        local_address: str | None = None,
        socket_options: Any = None,
    ) -> httpcore.NetworkStream:
        try:
            ips = resolve_allowed_ips(host, port, require_resolution=True)
        except BlockedUrlError:
            raise
        except OSError as exc:
            raise httpcore.ConnectError(str(exc)) from exc

        last_exc: Exception | None = None
        for ip in ips:
            try:
                return super().connect_tcp(
                    ip,
                    port,
                    timeout=timeout,
                    local_address=local_address,
                    socket_options=socket_options,
                )
            except (httpcore.ConnectError, httpcore.ConnectTimeout) as exc:
                last_exc = exc
        if last_exc is not None:
            raise last_exc
        raise httpcore.ConnectError(f"Unable to connect to {host}:{port}")

    def connect_unix_socket(
        self,
        path: str,
        timeout: float | None = None,
        socket_options: Any = None,
    ) -> httpcore.NetworkStream:
        raise BlockedUrlError("不允许访问本地 Unix 套接字")


class _PinnedAsyncBackend(httpcore.AsyncNetworkBackend):
    """Async DNS-pinned network backend preserving TLS SNI for the original hostname."""

    def __init__(self) -> None:
        self._inner = httpcore._backends.auto.AutoBackend()

    async def connect_tcp(
        self,
        host: str,
        port: int,
        timeout: float | None = None,
        local_address: str | None = None,
        socket_options: Any = None,
    ) -> httpcore.AsyncNetworkStream:
        try:
            ips = await anyio.to_thread.run_sync(
                lambda: resolve_allowed_ips(host, port, require_resolution=True)
            )
        except BlockedUrlError:
            raise
        except OSError as exc:
            raise httpcore.ConnectError(str(exc)) from exc

        last_exc: Exception | None = None
        for ip in ips:
            try:
                return await self._inner.connect_tcp(
                    ip,
                    port,
                    timeout=timeout,
                    local_address=local_address,
                    socket_options=socket_options,
                )
            except (httpcore.ConnectError, httpcore.ConnectTimeout) as exc:
                last_exc = exc
        if last_exc is not None:
            raise last_exc
        raise httpcore.ConnectError(f"Unable to connect to {host}:{port}")

    async def connect_unix_socket(
        self,
        path: str,
        timeout: float | None = None,
        socket_options: Any = None,
    ) -> httpcore.AsyncNetworkStream:
        raise BlockedUrlError("不允许访问本地 Unix 套接字")

    async def sleep(self, seconds: float) -> None:
        await self._inner.sleep(seconds)


class _PolicyHTTPTransport(httpx.HTTPTransport):
    def __init__(self, **kwargs: Any) -> None:
        super().__init__(**kwargs)
        if not hasattr(self._pool, "_network_backend"):
            raise RuntimeError("HTTP transport does not support DNS pinning")
        self._pool._network_backend = _PinnedSyncBackend()


class _PolicyAsyncHTTPTransport(httpx.AsyncHTTPTransport):
    def __init__(self, **kwargs: Any) -> None:
        super().__init__(**kwargs)
        if not hasattr(self._pool, "_network_backend"):
            raise RuntimeError("HTTP transport does not support DNS pinning")
        self._pool._network_backend = _PinnedAsyncBackend()


def _check_request(request: httpx.Request) -> None:
    ensure_allowed_url(str(request.url))


def _check_request_static(request: httpx.Request) -> None:
    ensure_allowed_url_static(str(request.url))


async def _check_async_request(request: httpx.Request) -> None:
    await anyio.to_thread.run_sync(ensure_allowed_url, str(request.url))


async def _check_async_request_static(request: httpx.Request) -> None:
    ensure_allowed_url_static(str(request.url))


def policy_client(**kwargs: Any) -> httpx.Client:
    """Build a client that checks the initial request and every redirect before sending."""
    hooks = dict(kwargs.pop("event_hooks", {}) or {})
    if kwargs.get("mounts") or kwargs.get("proxy"):
        raise ValueError("Outbound policy clients do not support proxy or transport mounts")
    if "transport" not in kwargs:
        transport_kwargs = {k: kwargs.pop(k) for k in _TRANSPORT_KWARGS if k in kwargs}
        kwargs["transport"] = _PolicyHTTPTransport(**transport_kwargs)
    check_hook = (
        _check_request_static
        if isinstance(kwargs["transport"], _PolicyHTTPTransport)
        else _check_request
    )
    hooks["request"] = [*hooks.get("request", []), check_hook]
    return httpx.Client(event_hooks=hooks, **kwargs)


def policy_async_client(**kwargs: Any) -> httpx.AsyncClient:
    """Async equivalent of :func:`policy_client`."""
    hooks = dict(kwargs.pop("event_hooks", {}) or {})
    if kwargs.get("mounts") or kwargs.get("proxy"):
        raise ValueError("Outbound policy clients do not support proxy or transport mounts")
    if "transport" not in kwargs:
        transport_kwargs = {k: kwargs.pop(k) for k in _TRANSPORT_KWARGS if k in kwargs}
        kwargs["transport"] = _PolicyAsyncHTTPTransport(**transport_kwargs)
    check_hook = (
        _check_async_request_static
        if isinstance(kwargs["transport"], _PolicyAsyncHTTPTransport)
        else _check_async_request
    )
    hooks["request"] = [*hooks.get("request", []), check_hook]
    return httpx.AsyncClient(event_hooks=hooks, **kwargs)


def _origin_of(url: str) -> tuple[str, str, int]:
    parsed = urlsplit(url)
    scheme = (parsed.scheme or "").lower()
    host = (parsed.hostname or "").lower()
    port = parsed.port if parsed.port is not None else (443 if scheme == "https" else 80)
    return scheme, host, port


def _clean_playwright_request_headers(raw_headers: dict[Any, Any]) -> dict[str, str]:
    cleaned: dict[str, str] = {}
    for key, value in raw_headers.items():
        if not isinstance(key, str) or not key or key.startswith(":"):
            continue
        if key.lower() in _HOP_BY_HOP_REQUEST_HEADERS:
            continue
        cleaned[key] = str(value)
    return cleaned


def _extract_playwright_request_headers(request: Any) -> dict[str, str]:
    raw_headers: dict[str, str] = {}
    all_headers_fn = getattr(request, "all_headers", None)
    if callable(all_headers_fn):
        try:
            raw_headers = dict(all_headers_fn() or {})
        except Exception:
            raw_headers = {}
    if not raw_headers:
        hdrs = getattr(request, "headers", None)
        if isinstance(hdrs, dict):
            raw_headers = dict(hdrs)
    return _clean_playwright_request_headers(raw_headers)


async def _maybe_await(value: Any) -> Any:
    if inspect.isawaitable(value):
        return await value
    return value


async def _extract_playwright_request_headers_async(request: Any) -> dict[str, str]:
    raw_headers: dict[str, str] = {}
    all_headers_fn = getattr(request, "all_headers", None)
    if callable(all_headers_fn):
        try:
            fetched = await _maybe_await(all_headers_fn())
            raw_headers = dict(fetched or {})
        except Exception:
            raw_headers = {}
    if not raw_headers:
        hdrs = getattr(request, "headers", None)
        if isinstance(hdrs, dict):
            raw_headers = dict(hdrs)
    return _clean_playwright_request_headers(raw_headers)


def _normalize_blocked_resource_types(
    blocked_resource_types: Iterable[str] | None,
) -> frozenset[str]:
    if blocked_resource_types is None:
        return _PW_DEFAULT_BLOCKED_RESOURCE_TYPES
    return frozenset(
        str(rt).strip().lower()
        for rt in blocked_resource_types
        if str(rt).strip()
    )


def _max_response_bytes_for_resource(
    resource_type: str,
    response_size_limits: Mapping[str, int] | None = None,
) -> int:
    rt = (resource_type or "").strip().lower()
    if response_size_limits is not None and rt in response_size_limits:
        cap = int(response_size_limits[rt])
    else:
        cap = _PW_RESOURCE_MAX_BYTES.get(rt, _PW_DEFAULT_RESOURCE_MAX_BYTES)
    return max(0, min(cap, _PW_MAX_RESPONSE_BYTES))


@asynccontextmanager
async def _borrowed_async_client(client: httpx.AsyncClient):
    yield client


def _is_closed_route_error(exc: Exception) -> bool:
    msg = str(exc).lower()
    return (
        "target page, context or browser has been closed" in msg
        or "route is already handled" in msg
        or "browser has been closed" in msg
    )


async def _safe_route_abort(route: Any, reason: str) -> None:
    try:
        await _maybe_await(route.abort(reason))
    except Exception as exc:
        if not _is_closed_route_error(exc):
            raise


async def _safe_route_fulfill(
    route: Any,
    *,
    status: int,
    headers: dict[str, str],
    body: bytes,
) -> None:
    try:
        await _maybe_await(route.fulfill(status=status, headers=headers, body=body))
    except Exception as exc:
        if not _is_closed_route_error(exc):
            raise


def _extract_playwright_request_body(request: Any) -> bytes | None:
    body = getattr(request, "post_data_buffer", None)
    if isinstance(body, (bytes, bytearray)):
        return bytes(body)
    post_data = getattr(request, "post_data", None)
    if isinstance(post_data, (bytes, bytearray)):
        return bytes(post_data)
    if isinstance(post_data, str):
        return post_data.encode("utf-8")
    return None


def _format_playwright_response_headers(response: httpx.Response) -> dict[str, str]:
    formatted: dict[str, str] = {}
    set_cookies: list[str] = []
    for key, value in response.headers.multi_items():
        low = key.lower()
        if low in _HOP_BY_HOP_RESPONSE_HEADERS:
            continue
        if low == "set-cookie":
            set_cookies.append(value)
            continue
        if low in formatted:
            formatted[low] = f"{formatted[low]}, {value}"
        else:
            formatted[low] = value
    if set_cookies:
        formatted["set-cookie"] = "\n".join(set_cookies)
    return formatted


def _merge_cookie_header(base: str | None, override: str | None) -> str | None:
    ordered: dict[str, str] = {}
    for raw in (base, override):
        if not raw:
            continue
        for part in raw.split(";"):
            item = part.strip()
            if not item or "=" not in item:
                continue
            name, val = item.split("=", 1)
            ordered[name.strip()] = val.strip()
    if not ordered:
        return None
    return "; ".join(f"{name}={val}" for name, val in ordered.items())


def enforce_playwright_route(
    route: Any,
    request: Any,
    *,
    context: Any = None,
    client: httpx.Client | None = None,
) -> None:
    """Validate and fulfill a Playwright request via the DNS-pinned policy client.

    Never falls back to unpinned ``route.continue_()`` so Chromium cannot perform
    an independent DNS lookup after validation (closing the DNS-rebinding window).
    """
    url = str(getattr(request, "url", "") or "")
    try:
        ensure_allowed_url_static(url)
    except BlockedUrlError:
        route.abort("blockedbyclient")
        return

    method = str(getattr(request, "method", None) or "GET").upper()
    headers = _extract_playwright_request_headers(request)
    body = _extract_playwright_request_body(request)

    initial_cookie: str | None = None
    for key in list(headers):
        if key.lower() == "cookie":
            initial_cookie = headers.pop(key)
    initial_origin = _origin_of(url)
    request_cookies = httpx.Cookies()

    def apply_scoped_cookies(req: httpx.Request) -> None:
        target = str(req.url)
        ensure_allowed_url_static(target)
        req.headers.pop("Cookie", None)
        request_cookies.set_cookie_header(req)
        jar_cookie = req.headers.get("cookie")
        if context is not None and callable(getattr(context, "cookies", None)):
            try:
                rows = context.cookies([target]) or []
            except Exception:
                rows = []
            ctx_cookie = "; ".join(
                f"{row['name']}={row['value']}"
                for row in rows
                if isinstance(row, dict) and row.get("name") is not None
            )
            merged = _merge_cookie_header(ctx_cookie or None, jar_cookie)
            if merged:
                req.headers["Cookie"] = merged
            else:
                req.headers.pop("Cookie", None)
            return

        if initial_cookie and _origin_of(target) == initial_origin:
            merged = _merge_cookie_header(initial_cookie, jar_cookie)
            if merged:
                req.headers["Cookie"] = merged
        elif not jar_cookie:
            req.headers.pop("Cookie", None)

    client_cm = (
        nullcontext(client)
        if client is not None
        else policy_client(
            follow_redirects=False,
            timeout=_PW_ROUTE_TIMEOUT,
            trust_env=False,
        )
    )

    try:
        with client_cm as active_client:
            req = active_client.build_request(
                method,
                url,
                headers=headers,
                content=body,
                timeout=_PW_ROUTE_TIMEOUT,
            )
            payload = bytearray()
            status_code = 0
            resp_headers: dict[str, str] = {}
            for hop in range(_PW_MAX_REDIRECTS + 1):
                apply_scoped_cookies(req)
                resp = active_client.send(req, stream=True, follow_redirects=False)
                try:
                    request_cookies.extract_cookies(resp)
                    client_cookies = getattr(active_client, "cookies", None)
                    if client_cookies is not None and callable(getattr(client_cookies, "clear", None)):
                        client_cookies.clear()
                    if resp.has_redirect_location:
                        if hop >= _PW_MAX_REDIRECTS:
                            raise httpx.TooManyRedirects(
                                "Exceeded maximum allowed redirects.", request=req
                            )
                        next_req = resp.next_request
                        if next_req is None:
                            route.abort("failed")
                            return
                        drained = 0
                        for chunk in resp.iter_bytes():
                            drained += len(chunk)
                            if drained > 64 * 1024:
                                break
                        req = next_req
                        continue

                    # Playwright fulfill needs the whole payload in memory. Bound the
                    # decoded body even if the server does not advertise its size.
                    for chunk in resp.iter_bytes():
                        if len(chunk) > _PW_MAX_RESPONSE_BYTES - len(payload):
                            route.abort("failed")
                            return
                        payload.extend(chunk)
                    status_code = resp.status_code
                    resp_headers = _format_playwright_response_headers(resp)
                    break
                finally:
                    resp.close()
    except BlockedUrlError:
        route.abort("blockedbyclient")
        return
    except (httpx.HTTPError, OSError):
        route.abort("failed")
        return

    route.fulfill(
        status=status_code,
        headers=resp_headers,
        body=bytes(payload),
    )


def enforce_playwright_websocket(ws: Any) -> None:
    """Block WebSocket egress from Playwright browser contexts."""
    ws.close(code=1008, reason="WebSocket blocked")


async def enforce_playwright_websocket_async(ws: Any) -> None:
    """Async counterpart of :func:`enforce_playwright_websocket`."""
    try:
        await _maybe_await(ws.close(code=1008, reason="WebSocket blocked"))
    except Exception as exc:
        if not _is_closed_route_error(exc):
            raise


async def enforce_playwright_route_async(
    route: Any,
    request: Any,
    *,
    context: Any = None,
    client: httpx.AsyncClient | None = None,
    blocked_resource_types: Iterable[str] | None = None,
    response_size_limits: Mapping[str, int] | None = None,
) -> None:
    """Validate and fulfill a Playwright request asynchronously via the DNS-pinned policy client.

    Aborts disallowed URLs and non-essential resource types immediately before querying
    browser cookies or issuing outbound HTTP calls. Never falls back to unpinned
    ``route.continue_()``.
    """
    url = str(getattr(request, "url", "") or "")
    try:
        ensure_allowed_url_static(url)
    except BlockedUrlError:
        await _safe_route_abort(route, "blockedbyclient")
        return

    resource_type = str(getattr(request, "resource_type", "") or "").strip().lower()
    blocked_types = _normalize_blocked_resource_types(blocked_resource_types)
    if resource_type and resource_type in blocked_types:
        await _safe_route_abort(route, "blockedbyclient")
        return

    max_response_bytes = _max_response_bytes_for_resource(resource_type, response_size_limits)
    method = str(getattr(request, "method", None) or "GET").upper()
    headers = await _extract_playwright_request_headers_async(request)
    body = _extract_playwright_request_body(request)

    initial_cookie: str | None = None
    for key in list(headers):
        if key.lower() == "cookie":
            initial_cookie = headers.pop(key)
    initial_origin = _origin_of(url)
    request_cookies = httpx.Cookies()

    async def apply_scoped_cookies(req: httpx.Request) -> None:
        target = str(req.url)
        ensure_allowed_url_static(target)
        req.headers.pop("Cookie", None)
        request_cookies.set_cookie_header(req)
        jar_cookie = req.headers.get("cookie")
        if context is not None and callable(getattr(context, "cookies", None)):
            try:
                rows = (await _maybe_await(context.cookies([target]))) or []
            except Exception:
                rows = []
            ctx_cookie = "; ".join(
                f"{row['name']}={row['value']}"
                for row in rows
                if isinstance(row, dict) and row.get("name") is not None
            )
            merged = _merge_cookie_header(ctx_cookie or None, jar_cookie)
            if merged:
                req.headers["Cookie"] = merged
            else:
                req.headers.pop("Cookie", None)
            return

        if initial_cookie and _origin_of(target) == initial_origin:
            merged = _merge_cookie_header(initial_cookie, jar_cookie)
            if merged:
                req.headers["Cookie"] = merged
        elif not jar_cookie:
            req.headers.pop("Cookie", None)

    client_cm = (
        _borrowed_async_client(client)
        if client is not None
        else policy_async_client(
            follow_redirects=False,
            timeout=_PW_ROUTE_TIMEOUT,
            trust_env=False,
        )
    )

    try:
        async with client_cm as active_client:
            req = active_client.build_request(
                method,
                url,
                headers=headers,
                content=body,
                timeout=_PW_ROUTE_TIMEOUT,
            )
            payload = bytearray()
            status_code = 0
            resp_headers: dict[str, str] = {}
            for hop in range(_PW_MAX_REDIRECTS + 1):
                await apply_scoped_cookies(req)
                resp = await active_client.send(req, stream=True, follow_redirects=False)
                try:
                    request_cookies.extract_cookies(resp)
                    client_cookies = getattr(active_client, "cookies", None)
                    if client_cookies is not None and callable(getattr(client_cookies, "clear", None)):
                        client_cookies.clear()
                    if resp.has_redirect_location:
                        if hop >= _PW_MAX_REDIRECTS:
                            raise httpx.TooManyRedirects(
                                "Exceeded maximum allowed redirects.", request=req
                            )
                        next_req = resp.next_request
                        if next_req is None:
                            await _safe_route_abort(route, "failed")
                            return
                        drained = 0
                        async for chunk in resp.aiter_bytes():
                            drained += len(chunk)
                            if drained > 64 * 1024:
                                break
                        req = next_req
                        continue

                    async for chunk in resp.aiter_bytes():
                        if len(chunk) > max_response_bytes - len(payload):
                            await _safe_route_abort(route, "failed")
                            return
                        payload.extend(chunk)
                    status_code = resp.status_code
                    resp_headers = _format_playwright_response_headers(resp)
                    break
                finally:
                    await resp.aclose()
    except asyncio.CancelledError:
        raise
    except BlockedUrlError:
        await _safe_route_abort(route, "blockedbyclient")
        return
    except (httpx.HTTPError, OSError):
        await _safe_route_abort(route, "failed")
        return

    await _safe_route_fulfill(
        route,
        status=status_code,
        headers=resp_headers,
        body=bytes(payload),
    )


async def configure_playwright_context_async(
    ctx: Any,
    *,
    blocked_resource_types: Iterable[str] | None = None,
    response_size_limits: Mapping[str, int] | None = None,
) -> Callable[[], Awaitable[None]]:
    """Register async DNS-pinned HTTP(S) routing and WebSocket blocking on a Playwright context.

    Returns an idempotent async cleanup callable that cancels in-flight route tasks and
    closes the shared ``policy_async_client``.
    """
    client = policy_async_client(
        follow_redirects=False,
        timeout=_PW_ROUTE_TIMEOUT,
        trust_env=False,
    )
    blocked_types = _normalize_blocked_resource_types(blocked_resource_types)
    limits = dict(response_size_limits) if response_size_limits is not None else None
    in_flight: set[asyncio.Task[Any]] = set()
    closed = False
    close_task: asyncio.Task[Any] | None = None

    async def close_client(*_args: Any, **_kwargs: Any) -> None:
        nonlocal closed
        current_task = asyncio.current_task()
        if close_task is not None and close_task is not current_task:
            await close_task
            return
        if closed:
            return
        closed = True
        pending = [t for t in list(in_flight) if t is not current_task and not t.done()]
        for task in pending:
            task.cancel()
        if pending:
            await asyncio.gather(*pending, return_exceptions=True)
        try:
            await client.aclose()
        except Exception:
            pass

    def schedule_close(*_args: Any, **_kwargs: Any) -> None:
        nonlocal close_task
        if closed:
            return
        try:
            loop = asyncio.get_running_loop()
        except RuntimeError:
            return
        if close_task is None or close_task.done():
            close_task = loop.create_task(close_client())

    async def handle_route(route: Any, request: Any) -> None:
        task = asyncio.current_task()
        if task is not None:
            in_flight.add(task)
        try:
            await enforce_playwright_route_async(
                route,
                request,
                context=ctx,
                client=client,
                blocked_resource_types=blocked_types,
                response_size_limits=limits,
            )
        finally:
            if task is not None:
                in_flight.discard(task)

    try:
        on_event = getattr(ctx, "on", None)
        if callable(on_event):
            on_event("close", schedule_close)

        await _maybe_await(ctx.route("**/*", handle_route))
        route_ws = getattr(ctx, "route_web_socket", None)
        if callable(route_ws):
            await _maybe_await(route_ws("**/*", enforce_playwright_websocket_async))
        else:
            log.warning("Playwright context missing route_web_socket; WebSocket interception unavailable")
    except Exception:
        await close_client()
        raise

    return close_client


def configure_playwright_context(ctx: Any) -> None:
    """Register pinned HTTP(S) routing and WebSocket blocking on a Playwright context."""
    client = policy_client(
        follow_redirects=False,
        timeout=_PW_ROUTE_TIMEOUT,
        trust_env=False,
    )
    closed = False

    def close_client(*_args: Any, **_kwargs: Any) -> None:
        nonlocal closed
        if closed:
            return
        closed = True
        try:
            client.close()
        except Exception:
            pass

    try:
        on_event = getattr(ctx, "on", None)
        if callable(on_event):
            on_event("close", close_client)

        ctx.route(
            "**/*",
            lambda route, request: enforce_playwright_route(
                route, request, context=ctx, client=client
            ),
        )
        route_ws = getattr(ctx, "route_web_socket", None)
        if callable(route_ws):
            route_ws("**/*", enforce_playwright_websocket)
        else:
            log.warning("Playwright context missing route_web_socket; WebSocket interception unavailable")
    except Exception:
        close_client()
        raise


def blocked_result_url(result: dict) -> tuple[str, str] | None:
    """Return the first blocked URL-bearing extraction field, if any."""
    seen: set[str] = set()
    for field in ("page_url", "direct_url", "preview_direct_url", "thumbnail"):
        value = result.get(field)
        if not isinstance(value, str):
            continue
        candidate = value.strip()
        if not candidate or candidate in seen:
            continue
        seen.add(candidate)
        blocked = is_blocked(candidate)
        if blocked:
            return field, blocked
        try:
            ensure_allowed_url(candidate)
        except BlockedUrlError as exc:
            return field, str(exc)
    return None


async def async_blocked_result_url(result: dict) -> tuple[str, str] | None:
    """Offload URL policy checks and synchronous DNS lookups off the event loop."""
    return await anyio.to_thread.run_sync(blocked_result_url, result)
