"""Shared outbound URL policy for HTTP and browser request boundaries."""

from __future__ import annotations

import ipaddress
import socket
from typing import Any
from urllib.parse import urlsplit

import anyio
import httpcore
import httpx

from .util import is_blocked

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


async def _check_async_request(request: httpx.Request) -> None:
    await anyio.to_thread.run_sync(ensure_allowed_url, str(request.url))


async def _check_async_request_static(request: httpx.Request) -> None:
    ensure_allowed_url_static(str(request.url))


def policy_client(**kwargs: Any) -> httpx.Client:
    """Build a client that checks the initial request and every redirect before sending."""
    hooks = dict(kwargs.pop("event_hooks", {}) or {})
    hooks["request"] = [*hooks.get("request", []), _check_request]
    if kwargs.get("mounts") or kwargs.get("proxy"):
        raise ValueError("Outbound policy clients do not support proxy or transport mounts")
    if "transport" not in kwargs:
        transport_kwargs = {k: kwargs.pop(k) for k in _TRANSPORT_KWARGS if k in kwargs}
        kwargs["transport"] = _PolicyHTTPTransport(**transport_kwargs)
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


def enforce_playwright_route(route: Any, request: Any) -> None:
    """Abort a blocked Playwright request before Chromium sends it."""
    try:
        validate_and_resolve_url(str(request.url), require_resolution=True)
    except BlockedUrlError:
        route.abort("blockedbyclient")
        return
    route.continue_()


def blocked_result_url(result: dict) -> tuple[str, str] | None:
    """Return the first blocked URL-bearing extraction field, if any."""
    for field in ("page_url", "direct_url", "preview_direct_url", "thumbnail"):
        value = result.get(field)
        if not isinstance(value, str):
            continue
        candidate = value.strip()
        if not candidate:
            continue
        blocked = is_blocked(candidate)
        if blocked:
            return field, blocked
        try:
            ensure_allowed_url(candidate)
        except BlockedUrlError as exc:
            return field, str(exc)
    return None
