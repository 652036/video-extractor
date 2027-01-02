"""Isolate request cookies and carry only safe headers across media redirects."""

from __future__ import annotations

from contextlib import suppress
from http.cookiejar import DefaultCookiePolicy
import time

import anyio
import httpx


class NoStoreCookiePolicy(DefaultCookiePolicy):
    """Prevent the shared media client from storing or sending any cookies."""

    def set_ok(self, cookie, request) -> bool:
        return False

    def return_ok(self, cookie, request) -> bool:
        return False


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


def _is_https_upgrade(source: httpx.URL, target: httpx.URL) -> bool:
    return (
        source.scheme == "http"
        and target.scheme == "https"
        and source.host == target.host
        and _default_port(source) == 80
        and _default_port(target) == 443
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


def _redirect_headers(request: httpx.Request, next_url: httpx.URL) -> httpx.Headers:
    headers = httpx.Headers(request.headers)
    if not _same_origin(request.url, next_url):
        if not _is_https_upgrade(request.url, next_url):
            allowed = {"accept", "accept-encoding", "accept-language", "range", "referer", "user-agent"}
            headers = httpx.Headers([(key, value) for key, value in headers.multi_items() if key in allowed])
            referer = headers.pop("Referer", None)
            if referer:
                with suppress(httpx.InvalidURL):
                    referer_url = httpx.URL(referer)
                    if referer_url.scheme in {"http", "https"} and referer_url.host:
                        headers["Referer"] = str(httpx.URL(
                            scheme=referer_url.scheme, host=referer_url.host, port=referer_url.port, path="/"
                        ))
        headers.pop("Host", None)
    headers.pop("Cookie", None)
    return headers


async def open_media_response(
    client: httpx.AsyncClient,
    url: str,
    headers: dict[str, str],
    cookies: httpx.Cookies,
    *,
    max_redirects: int,
    deadline: float | None = None,
) -> httpx.Response:
    current_url: str | httpx.URL = url
    current_headers = httpx.Headers(headers)
    for _ in range(max_redirects + 1):
        if deadline is not None and time.monotonic() > deadline:
            raise TimeoutError("候选媒体读取超时")
        current_headers.pop("Cookie", None)
        req = client.build_request("GET", current_url, headers=current_headers)
        req.headers.pop("Cookie", None)
        cookies.set_cookie_header(req)
        resp = await client.send(req, stream=True, follow_redirects=False)
        if not resp.has_redirect_location:
            return resp
        try:
            cookies.extract_cookies(resp)
            next_url = _resolve_redirect_url(req, resp)
            current_headers = _redirect_headers(req, next_url)
            current_url = next_url
        finally:
            with anyio.CancelScope(shield=True):
                await resp.aclose()
    raise httpx.TooManyRedirects(f"Exceeded {max_redirects} redirects")


def open_media_response_sync(
    client: httpx.Client,
    url: str,
    headers: dict[str, str],
    cookies: httpx.Cookies,
    *,
    max_redirects: int,
    deadline: float | None = None,
) -> httpx.Response:
    current_url: str | httpx.URL = url
    current_headers = httpx.Headers(headers)
    for _ in range(max_redirects + 1):
        if deadline is not None and time.monotonic() > deadline:
            raise TimeoutError("候选媒体读取超时")
        current_headers.pop("Cookie", None)
        req = client.build_request("GET", current_url, headers=current_headers)
        req.headers.pop("Cookie", None)
        cookies.set_cookie_header(req)
        resp = client.send(req, stream=True, follow_redirects=False)
        if not resp.has_redirect_location:
            return resp
        try:
            cookies.extract_cookies(resp)
            next_url = _resolve_redirect_url(req, resp)
            current_headers = _redirect_headers(req, next_url)
            current_url = next_url
        finally:
            resp.close()
    raise httpx.TooManyRedirects(f"Exceeded {max_redirects} redirects")
