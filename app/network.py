"""Shared outbound URL policy for HTTP and browser request boundaries."""

from __future__ import annotations

from typing import Any

import httpx

from .util import is_blocked


class BlockedUrlError(ValueError):
    """Raised before an outbound request can contact a policy-blocked URL."""


def ensure_allowed_url(url: str) -> None:
    blocked = is_blocked(url)
    if blocked:
        raise BlockedUrlError(f"不支持会员/DRM 平台：{blocked}")


def _check_request(request: httpx.Request) -> None:
    ensure_allowed_url(str(request.url))


async def _check_async_request(request: httpx.Request) -> None:
    ensure_allowed_url(str(request.url))


def policy_client(**kwargs: Any) -> httpx.Client:
    """Build a client that checks the initial request and every redirect before sending."""
    hooks = dict(kwargs.pop("event_hooks", {}) or {})
    hooks["request"] = [*hooks.get("request", []), _check_request]
    return httpx.Client(event_hooks=hooks, **kwargs)


def policy_async_client(**kwargs: Any) -> httpx.AsyncClient:
    """Async equivalent of :func:`policy_client`."""
    hooks = dict(kwargs.pop("event_hooks", {}) or {})
    hooks["request"] = [*hooks.get("request", []), _check_async_request]
    return httpx.AsyncClient(event_hooks=hooks, **kwargs)


def enforce_playwright_route(route: Any, request: Any) -> None:
    """Abort a blocked Playwright request before Chromium sends it."""
    try:
        ensure_allowed_url(str(request.url))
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
        if not candidate.lower().startswith(("http://", "https://")):
            continue
        blocked = is_blocked(candidate)
        if blocked:
            return field, blocked
    return None
