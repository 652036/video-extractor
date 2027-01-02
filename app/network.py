"""Shared outbound URL policy for HTTP and browser request boundaries."""

from __future__ import annotations

from collections.abc import Collection
from contextlib import nullcontext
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

    cleaned: dict[str, str] = {}
    for key, value in raw_headers.items():
        if not isinstance(key, str) or not key or key.startswith(":"):
            continue
        if key.lower() in _HOP_BY_HOP_REQUEST_HEADERS:
            continue
        cleaned[key] = str(value)
    return cleaned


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


_RESULT_URL_FIELDS = ("page_url", "direct_url", "preview_direct_url", "thumbnail")


def _resolve_policy_host(hostname: str, port: int) -> None:
    try:
        resolve_allowed_ips(hostname, port, require_resolution=False)
    except OSError as exc:
        raise BlockedUrlError(f"无法解析目标地址：{hostname}") from exc


def _collect_result_url_dns_targets(
    result: dict,
    *,
    skip_dns_fields: Collection[str] = (),
) -> tuple[tuple[str, str] | None, list[tuple[str, str, int]]]:
    """Run static URL checks in canonical field order and collect unique hostnames needing DNS."""
    static_cache: dict[str, tuple[str, int, str | None]] = {}
    seen_hosts: set[str] = set()
    targets: list[tuple[str, str, int]] = []
    skip_set = frozenset(skip_dns_fields)

    for field in _RESULT_URL_FIELDS:
        value = result.get(field)
        if not isinstance(value, str):
            continue
        candidate = value.strip()
        if not candidate:
            continue
        cached = static_cache.get(candidate)
        if cached is None:
            blocked = is_blocked(candidate)
            if blocked:
                return (field, blocked), []
            try:
                cached = _validate_url_static(candidate)
            except BlockedUrlError as exc:
                return (field, str(exc)), []
            static_cache[candidate] = cached
        if field in skip_set:
            continue
        normalized, effective_port, ip_literal = cached
        if ip_literal is None and normalized not in seen_hosts:
            seen_hosts.add(normalized)
            targets.append((field, normalized, effective_port))

    return None, targets


def blocked_result_url(
    result: dict,
    *,
    skip_dns_fields: Collection[str] = (),
) -> tuple[str, str] | None:
    """Return the first blocked URL-bearing extraction field, if any."""
    violation, targets = _collect_result_url_dns_targets(result, skip_dns_fields=skip_dns_fields)
    if violation is not None:
        return violation
    for field, hostname, effective_port in targets:
        try:
            _resolve_policy_host(hostname, effective_port)
        except BlockedUrlError as exc:
            return field, str(exc)
    return None


async def async_blocked_result_url(
    result: dict,
    *,
    skip_dns_fields: Collection[str] = (),
) -> tuple[str, str] | None:
    """Run static URL checks in field order and resolve unique hostnames concurrently off-loop."""
    violation, targets = _collect_result_url_dns_targets(result, skip_dns_fields=skip_dns_fields)
    if violation is not None or not targets:
        return violation
    if len(targets) == 1:
        field, hostname, effective_port = targets[0]
        try:
            await anyio.to_thread.run_sync(_resolve_policy_host, hostname, effective_port)
        except BlockedUrlError as exc:
            return field, str(exc)
        return None

    errors: list[tuple[str, str] | None] = [None] * len(targets)

    async def _check_one(index: int, field: str, hostname: str, effective_port: int) -> None:
        try:
            await anyio.to_thread.run_sync(_resolve_policy_host, hostname, effective_port)
        except BlockedUrlError as exc:
            errors[index] = (field, str(exc))

    async with anyio.create_task_group() as tg:
        for idx, (field, hostname, effective_port) in enumerate(targets):
            tg.start_soon(_check_one, idx, field, hostname, effective_port)

    for err in errors:
        if err is not None:
            return err
    return None
