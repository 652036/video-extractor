"""Check candidates inside the existing killable extraction worker, before accepting a winner."""

from __future__ import annotations

import asyncio
from contextlib import suppress
from http.cookiejar import CookieJar, DefaultCookiePolicy
import time
from urllib.parse import urlsplit

import anyio
import httpx

from .cookies import CookieOpts, current, httpx_cookie_jar
from .media_content import media_kind
from .network import BlockedUrlError, async_blocked_result_url, blocked_result_url, policy_async_client, policy_client

PROBE_BYTES = 4096
PROBE_SECONDS = 8.0
_MAX_REDIRECTS = 5
_PROBE_TIMEOUT = httpx.Timeout(PROBE_SECONDS, connect=4.0)
_PROBE_LIMITS = httpx.Limits(
    max_connections=32,
    max_keepalive_connections=16,
    keepalive_expiry=30.0,
)
_CLIENT: httpx.AsyncClient | None = None
_CLIENT_LOOP: asyncio.AbstractEventLoop | None = None


class _NoStoreCookiePolicy(DefaultCookiePolicy):
    """Prevent the shared validation client from storing or sending any cookies."""

    def set_ok(self, cookie, request) -> bool:
        return False

    def return_ok(self, cookie, request) -> bool:
        return False


def _get_client() -> httpx.AsyncClient:
    global _CLIENT, _CLIENT_LOOP
    try:
        loop = asyncio.get_running_loop()
    except RuntimeError:
        loop = None
    if _CLIENT is None or _CLIENT.is_closed or (loop is not None and _CLIENT_LOOP is not loop):
        _CLIENT = policy_async_client(
            follow_redirects=False,
            timeout=_PROBE_TIMEOUT,
            limits=_PROBE_LIMITS,
            cookies=CookieJar(policy=_NoStoreCookiePolicy()),
        )
        _CLIENT_LOOP = loop
    return _CLIENT


async def close_client() -> None:
    """Close the shared media validation HTTP client."""
    global _CLIENT, _CLIENT_LOOP
    client, _CLIENT, _CLIENT_LOOP = _CLIENT, None, None
    if client is not None and not client.is_closed:
        await client.aclose()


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
        raise BlockedUrlError(f"Unsupported redirect scheme: {next_url.scheme}")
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


async def _open_probe_response(
    client: httpx.AsyncClient,
    url: str,
    headers: dict[str, str],
    cookies: httpx.Cookies,
    deadline: float,
) -> httpx.Response:
    current_url: str | httpx.URL = url
    current_headers = httpx.Headers(headers)
    for _ in range(_MAX_REDIRECTS + 1):
        if time.monotonic() > deadline:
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
    raise httpx.TooManyRedirects(f"Exceeded {_MAX_REDIRECTS} redirects")


def _probe(url: str, page_url: str | None, headers: dict | None) -> dict:
    # Use the same request headers and scoped cookie policy as the actual download.
    from .download import _dl_headers

    parsed = urlsplit(url)
    if parsed.scheme not in {"http", "https"} or not parsed.hostname:
        return {"error": "候选地址不是有效的 HTTP(S) 媒体地址"}
    request_headers = _dl_headers(url, page_url, extra_headers=headers)
    request_headers.update({"Range": f"bytes=0-{PROBE_BYTES - 1}", "Accept-Encoding": "identity"})
    cookies = httpx.Cookies(httpx_cookie_jar())

    def apply_cookie_scope(request: httpx.Request) -> None:
        request.headers.pop("Cookie", None)
        cookies.set_cookie_header(request)

    deadline = time.monotonic() + PROBE_SECONDS
    with policy_client(
        follow_redirects=True,
        timeout=httpx.Timeout(PROBE_SECONDS, connect=4.0),
        max_redirects=5,
        headers=request_headers,
        cookies=cookies.jar,
        event_hooks={"request": [apply_cookie_scope]},
    ) as client:
        with client.stream("GET", url) as response:
            if response.status_code not in {200, 206}:
                return {"error": f"候选媒体地址返回 HTTP {response.status_code}", "http_status": response.status_code}
            if response.status_code == 206 and not response.headers.get("content-range", "").startswith("bytes 0-"):
                return {"error": "候选媒体返回了错误的分段范围"}
            prefix = bytearray()
            for chunk in response.iter_bytes(chunk_size=1024):
                if time.monotonic() > deadline:
                    return {"error": "候选媒体读取超时"}
                prefix.extend(chunk[: PROBE_BYTES - len(prefix)])
                if len(prefix) >= PROBE_BYTES:
                    break
            kind = media_kind(bytes(prefix), response.headers.get("content-type", ""))
            if not kind:
                return {"error": "候选地址未返回可识别的视频内容（可能是网页、错误响应或失效地址）"}
            return {"kind": kind, "http_status": response.status_code}


async def _probe_async(url: str, page_url: str | None, headers: dict | None) -> dict:
    # Use the same request headers, outbound URL policy, and scoped cookie policy as _probe.
    from .download import _dl_headers

    parsed = urlsplit(url)
    if parsed.scheme not in {"http", "https"} or not parsed.hostname:
        return {"error": "候选地址不是有效的 HTTP(S) 媒体地址"}
    request_headers = _dl_headers(url, page_url, extra_headers=headers)
    request_headers.update({"Range": f"bytes=0-{PROBE_BYTES - 1}", "Accept-Encoding": "identity"})
    opts = current()
    if opts.cookiefile:
        jar = await asyncio.to_thread(httpx_cookie_jar, opts)
    else:
        jar = httpx_cookie_jar(CookieOpts())
    cookies = httpx.Cookies(jar)

    deadline = time.monotonic() + PROBE_SECONDS
    client = _get_client()
    response = await _open_probe_response(client, url, request_headers, cookies, deadline)
    try:
        if response.status_code not in {200, 206}:
            return {"error": f"候选媒体地址返回 HTTP {response.status_code}", "http_status": response.status_code}
        if response.status_code == 206 and not response.headers.get("content-range", "").startswith("bytes 0-"):
            return {"error": "候选媒体返回了错误的分段范围"}
        declared_len = response.headers.get("content-length")
        can_drain_206 = (
            response.status_code == 206
            and (
                declared_len is None
                or (declared_len.isascii() and declared_len.isdigit() and int(declared_len) <= PROBE_BYTES)
            )
        )
        prefix = bytearray()
        total_read = 0
        chunks = response.aiter_bytes(chunk_size=1024)
        try:
            async for chunk in chunks:
                if time.monotonic() > deadline:
                    return {"error": "候选媒体读取超时"}
                total_read += len(chunk)
                if len(prefix) < PROBE_BYTES:
                    prefix.extend(chunk[: PROBE_BYTES - len(prefix)])
                if len(prefix) >= PROBE_BYTES:
                    if can_drain_206 and total_read <= PROBE_BYTES:
                        remaining = deadline - time.monotonic()
                        if remaining > 0:
                            with suppress(TimeoutError, httpx.HTTPError):
                                await asyncio.wait_for(anext(chunks, b""), timeout=min(remaining, 0.5))
                    break
        finally:
            with anyio.CancelScope(shield=True):
                with suppress(Exception):
                    await chunks.aclose()
        kind = media_kind(bytes(prefix), response.headers.get("content-type", ""))
        if not kind:
            return {"error": "候选地址未返回可识别的视频内容（可能是网页、错误响应或失效地址）"}
        return {"kind": kind, "http_status": response.status_code}
    finally:
        with anyio.CancelScope(shield=True):
            await response.aclose()


def _prepare_validation(result: dict) -> tuple[dict | None, dict | None]:
    out = dict(result)
    # A yt-dlp or you-get merge result describes formats, not a verified downloadable single file.
    merge_metadata = bool(out.get("needs_merge")) and out.get("extractor") in {"yt-dlp", "you-get"}
    browser_cookie_download = out.get("extractor") == "yt-dlp" and bool(current().cookies_from_browser)
    direct = out.get("direct_url")
    target = out.get("preview_direct_url") if merge_metadata else direct
    if not isinstance(target, str) or not target:
        if merge_metadata:
            out.update(
                media_verification="requires_merge",
                preview_available=False,
                preview_direct_url=None,
                media_warning=out.get("media_warning") or "该视频需要合并音视频轨道，暂无可用的单文件预览",
            )
            return out, None
        return {"ok": False, "error": "解析结果缺少可检查的媒体地址", "resolved_url": out.get("resolved_url")}, None
    headers = out.get("preview_http_headers") if merge_metadata and target != direct else None
    if headers is None:
        headers = out.get("http_headers") if target == direct else None
    return None, {
        "out": out,
        "target": target,
        "headers": headers,
        "merge_metadata": merge_metadata,
        "browser_cookie_download": browser_cookie_download,
        "direct": direct,
    }


def _optional_preview(ctx: dict, probe: dict) -> str | None:
    if probe.get("error") or ctx["merge_metadata"]:
        return None
    preview = ctx["out"].get("preview_direct_url")
    if isinstance(preview, str) and preview and preview != ctx["direct"]:
        return preview
    return None


def _finalize_validation(
    out: dict,
    probe: dict,
    *,
    preview_probe: dict | None,
    merge_metadata: bool,
    browser_cookie_download: bool,
    direct: str | None,
) -> dict:
    if probe.get("error"):
        if merge_metadata or browser_cookie_download:
            out.update(
                media_verification="preview_unavailable",
                media_warning=probe["error"],
                preview_available=False,
                preview_direct_url=None,
            )
            if browser_cookie_download:
                # Browser cookies are loaded by yt-dlp, not flattened into this HTTP probe.
                # Preserve format metadata and force a scoped yt-dlp download instead of
                # presenting the unverified address as an ordinary direct download.
                out.update(needs_merge=True, direct_url=None)
            return out
        return {
            "ok": False,
            "error": probe["error"],
            "media_verification": "unavailable",
            "resolved_url": out.get("resolved_url"),
        }
    kind = probe["kind"]
    manifest = kind in {"hls", "dash"}
    out.update(
        media_verification="manifest" if manifest else "header",
        preview_available=not manifest,
        _media_checked=True,
    )
    if not merge_metadata:
        if manifest:
            out.update(needs_merge=True, ext="m3u8" if kind == "hls" else "mpd")
        elif out.get("ext") not in {"mp4", "m4v", "mov", "webm", "flv", "ogg"}:
            out["ext"] = kind
        preview = out.get("preview_direct_url")
        if isinstance(preview, str) and preview and preview != direct:
            assert preview_probe is not None
            if preview_probe.get("error"):
                out.update(
                    preview_available=False,
                    preview_direct_url=None,
                    preview_http_headers={},
                    media_warning=out.get("media_warning") or preview_probe["error"],
                )
            elif preview_probe["kind"] in {"hls", "dash"}:
                out.update(
                    preview_available=False,
                    preview_direct_url=None,
                    preview_http_headers={},
                    media_warning=out.get("media_warning") or "候选预览地址返回了流媒体清单，暂不支持直接预览",
                )
            else:
                out.update(
                    preview_available=True,
                    preview_direct_url=preview,
                )
        else:
            # The verified direct resource is also the progressive preview resource.
            out["preview_direct_url"] = None if manifest else direct
    return out


def validate_result(result: dict) -> dict:
    if not result or not result.get("ok"):
        return result
    # Only our own validator sets this internal field, after checking a candidate.
    # WebParser validates each backend before racing; its enclosing worker must not re-probe it.
    if result.get("_media_checked") is True:
        return result
    violation = blocked_result_url(result)
    if violation:
        field, blocked = violation
        return {"ok": False, "blocked": True, "error": f"不支持会员/DRM 平台：{blocked}（{field}）"}
    early, ctx = _prepare_validation(result)
    if early is not None:
        return early
    assert ctx is not None
    out = ctx["out"]
    try:
        probe = _probe(ctx["target"], out.get("page_url"), ctx["headers"])
    except BlockedUrlError as error:
        return {"ok": False, "blocked": True, "error": str(error)}
    except Exception:
        probe = {"error": "候选媒体读取失败或超时，尚未确认可用"}
    preview_probe = None
    preview = _optional_preview(ctx, probe)
    if preview:
        try:
            preview_probe = _probe(preview, out.get("page_url"), out.get("preview_http_headers"))
        except BlockedUrlError as error:
            # Keep URL policy failures distinct from ordinary playback errors.
            return {"ok": False, "blocked": True, "error": str(error)}
        except Exception:
            preview_probe = {"error": "候选媒体读取失败或超时，尚未确认可用"}
    return _finalize_validation(
        out,
        probe,
        preview_probe=preview_probe,
        merge_metadata=ctx["merge_metadata"],
        browser_cookie_download=ctx["browser_cookie_download"],
        direct=ctx["direct"],
    )


async def validate_result_async(result: dict) -> dict:
    if not result or not result.get("ok"):
        return result
    if result.get("_media_checked") is True:
        return result
    violation = await async_blocked_result_url(result)
    if violation:
        field, blocked = violation
        return {"ok": False, "blocked": True, "error": f"不支持会员/DRM 平台：{blocked}（{field}）"}
    early, ctx = _prepare_validation(result)
    if early is not None:
        return early
    assert ctx is not None
    out = ctx["out"]
    preview: str | None = None
    if not ctx["merge_metadata"]:
        candidate_preview = out.get("preview_direct_url")
        if isinstance(candidate_preview, str) and candidate_preview and candidate_preview != ctx["direct"]:
            preview = candidate_preview

    if preview is not None:
        probe_res, preview_res = await asyncio.gather(
            _probe_async(ctx["target"], out.get("page_url"), ctx["headers"]),
            _probe_async(preview, out.get("page_url"), out.get("preview_http_headers")),
            return_exceptions=True,
        )
    else:
        try:
            probe_res = await _probe_async(ctx["target"], out.get("page_url"), ctx["headers"])
        except BaseException as exc:
            probe_res = exc
        preview_res = None

    if isinstance(probe_res, BaseException):
        if isinstance(probe_res, BlockedUrlError):
            return {"ok": False, "blocked": True, "error": str(probe_res)}
        if not isinstance(probe_res, Exception):
            raise probe_res
        probe = {"error": "候选媒体读取失败或超时，尚未确认可用"}
    else:
        probe = probe_res

    preview_probe = None
    if preview is not None:
        if isinstance(preview_res, BaseException):
            if isinstance(preview_res, BlockedUrlError):
                # Keep URL policy failures distinct from ordinary playback errors.
                return {"ok": False, "blocked": True, "error": str(preview_res)}
            if not isinstance(preview_res, Exception):
                raise preview_res
            preview_probe = {"error": "候选媒体读取失败或超时，尚未确认可用"}
        else:
            preview_probe = preview_res

    return _finalize_validation(
        out,
        probe,
        preview_probe=preview_probe,
        merge_metadata=ctx["merge_metadata"],
        browser_cookie_download=ctx["browser_cookie_download"],
        direct=ctx["direct"],
    )
