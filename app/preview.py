"""In-page video preview: reverse-proxy the CDN so the browser can play it."""

from __future__ import annotations

import asyncio
from http.cookiejar import CookieJar, DefaultCookiePolicy
import logging
from pathlib import Path
import time

import anyio
import httpx
from fastapi import APIRouter, HTTPException, Query, Request
from fastapi.responses import JSONResponse, Response, StreamingResponse
from starlette.background import BackgroundTask

from .config import DOWNLOAD_TIMEOUT, MAX_PREVIEW_BYTES, MAX_PREVIEW_STREAMS, PREVIEW_TIMEOUT
from .cookies import CookieOpts, httpx_cookie_jar
from .download import _dl_headers
from .jobs import STORE
from .network import ensure_allowed_url, policy_async_client
from .resources import PREVIEW_ADMISSION, PREVIEW_RATE
from .util import is_hls

log = logging.getLogger("video_extractor")

router = APIRouter()

_TIMEOUT = httpx.Timeout(connect=20.0, read=DOWNLOAD_TIMEOUT, write=30.0, pool=20.0)
_LIMITS = httpx.Limits(
    max_connections=MAX_PREVIEW_STREAMS * 2,
    max_keepalive_connections=MAX_PREVIEW_STREAMS,
    keepalive_expiry=30.0,
)
_MAX_REDIRECTS = 20
_UNSUPPORTED = {"ok": False, "error": "该格式暂不支持预览"}
_ACTIVE_PREVIEWS: set[_PreviewTransfer] = set()
_CLIENT: httpx.AsyncClient | None = None


class _NoStoreCookiePolicy(DefaultCookiePolicy):
    """Prevent the shared preview client from storing or sending any cookies."""

    def set_ok(self, cookie, request) -> bool:
        return False

    def return_ok(self, cookie, request) -> bool:
        return False


def _get_client() -> httpx.AsyncClient:
    global _CLIENT
    if _CLIENT is None or _CLIENT.is_closed:
        _CLIENT = policy_async_client(
            follow_redirects=False,
            timeout=_TIMEOUT,
            limits=_LIMITS,
            cookies=CookieJar(policy=_NoStoreCookiePolicy()),
        )
    return _CLIENT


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
            headers.pop("Authorization", None)
        headers.pop("Host", None)
    headers.pop("Cookie", None)
    return headers


async def _open_upstream(
    client: httpx.AsyncClient,
    url: str,
    headers: dict[str, str],
    cookies: httpx.Cookies,
) -> httpx.Response:
    current_url: str | httpx.URL = url
    current_headers = httpx.Headers(headers)
    for _ in range(_MAX_REDIRECTS + 1):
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
        except BaseException:
            await resp.aclose()
            raise
        await resp.aclose()
    raise httpx.TooManyRedirects(f"Exceeded {_MAX_REDIRECTS} redirects")


class _PreviewTransfer:
    """One preview owns its upstream response stream and admission lease until closed."""

    def __init__(self, lease) -> None:
        self.lease = lease
        self.response: httpx.Response | None = None
        self.closed = False
        _ACTIVE_PREVIEWS.add(self)

    async def close(self) -> None:
        if self.closed:
            return
        self.closed = True
        try:
            # Starlette cancels the response task group on browser disconnect.
            # Cleanup must still finish under that cancelled scope.
            with anyio.CancelScope(shield=True):
                if self.response is not None:
                    await self.response.aclose()
        finally:
            self.lease.release()
            _ACTIVE_PREVIEWS.discard(self)


class _PreviewStreamingResponse(StreamingResponse):
    async def __call__(self, scope, receive, send) -> None:
        try:
            await super().__call__(scope, receive, send)
        finally:
            # Background tasks alone are skipped if sending response headers fails
            # or the response is cancelled before its iterator starts.
            if self.background is not None:
                with anyio.CancelScope(shield=True):
                    await self.background()


async def close_client() -> None:
    """Close active preview transfers and tear down the shared preview client."""
    global _CLIENT
    await asyncio.gather(*(transfer.close() for transfer in tuple(_ACTIVE_PREVIEWS)), return_exceptions=True)
    client, _CLIENT = _CLIENT, None
    if client is not None and not client.is_closed:
        await client.aclose()


def _media_type(upstream: str | None, ext: str | None) -> str:
    ct = (upstream or "").split(";")[0].strip().lower()
    if ct.startswith("video/") or ct in {"application/octet-stream", "application/mp4"}:
        return upstream.split(";")[0].strip() if upstream else "video/mp4"
    ext = (ext or "").lower().lstrip(".")
    if ext in {"webm"}:
        return "video/webm"
    if ext in {"mov", "qt"}:
        return "video/quicktime"
    if ext in {"m4v"}:
        return "video/x-m4v"
    return "video/mp4"


@router.api_route("/api/preview", methods=["GET", "HEAD"])
async def preview(request: Request, job: str = Query(..., min_length=8, max_length=64)):
    principal = request.client.host if request.client else "local"
    if not PREVIEW_RATE.allow(principal):
        raise HTTPException(429, "请求过于频繁，请稍后重试")
    item = STORE.get(job)
    if item is None:
        raise HTTPException(404, "任务不存在或已过期，请重新解析")
    lease = PREVIEW_ADMISSION.try_acquire()
    if lease is None:
        raise HTTPException(429, "预览连接过多，请稍后重试")

    # Serve already-downloaded local file directly (supports Range/seeking even for merged DASH/HLS).
    try:
        if item.filepath and Path(item.filepath).is_file() and Path(item.filepath).stat().st_size > 0:
            return _local_response(Path(item.filepath), request, item.ext, lease)
    except ValueError as exc:
        lease.release()
        raise HTTPException(416, str(exc)) from exc
    except BaseException:
        lease.release()
        raise

    transfer = _PreviewTransfer(lease)
    handed_off = False
    try:
        extra = item.extra or {}
        if extra.get("preview_available") is False:
            return JSONResponse(_UNSUPPORTED, status_code=415)
        target_url = extra.get("preview_direct_url") or item.direct_url
        if not target_url or not str(target_url).startswith("http") or is_hls(target_url):
            return JSONResponse(_UNSUPPORTED, status_code=415)
        try:
            ensure_allowed_url(str(target_url))
        except ValueError as exc:
            raise HTTPException(403, str(exc)) from exc

        headers = _dl_headers(target_url, item.page_url, extra_headers=extra.get("http_headers"))
        headers["Accept-Encoding"] = "identity"
        rng = request.headers.get("range")
        if request.method == "HEAD" and not rng:
            # Avoid initiating a full upstream body transfer for HEAD metadata probes.
            headers["Range"] = "bytes=0-0"
        else:
            try:
                headers["Range"] = _bounded_range(rng)
            except ValueError as exc:
                raise HTTPException(416, str(exc)) from exc

        opts = CookieOpts(
            cookiefile=extra.get("cookiefile"),
            cookies_from_browser=extra.get("cookies_from_browser"),
        )
        started = time.monotonic()
        try:
            if opts.cookiefile:
                jar = await asyncio.to_thread(httpx_cookie_jar, opts)
            else:
                jar = httpx_cookie_jar(CookieOpts())
            cookies = httpx.Cookies(jar)
            client = _get_client()
            transfer.response = await asyncio.wait_for(
                _open_upstream(client, str(target_url), headers, cookies),
                timeout=PREVIEW_TIMEOUT,
            )
        except Exception as exc:
            log.warning("preview upstream open failed job=%s error_type=%s", job, type(exc).__name__)
            raise HTTPException(502, "预览失败") from exc
        resp = transfer.response

        if resp.status_code >= 400:
            log.warning("preview upstream status=%s job=%s", resp.status_code, job)
            raise HTTPException(502, "预览失败")

        declared = resp.headers.get("content-length")
        if declared and declared.isdigit() and int(declared) > MAX_PREVIEW_BYTES:
            raise HTTPException(502, "预览响应超过单次传输上限")

        status = 206 if resp.status_code == 206 else 200
        media = _media_type(resp.headers.get("content-type"), item.ext)
        out = {
            "Accept-Ranges": resp.headers.get("accept-ranges") or "bytes",
            "Content-Disposition": "inline",
            "Cache-Control": "no-store",
        }
        if resp.headers.get("content-range"):
            out["Content-Range"] = resp.headers["content-range"]
        if resp.headers.get("content-length"):
            out["Content-Length"] = resp.headers["content-length"]

        if request.method == "HEAD":
            # If we probed with Range: bytes=0-0, derive full Content-Length from Content-Range.
            if not rng and resp.headers.get("content-range") and "/" in resp.headers["content-range"]:
                total = resp.headers["content-range"].rsplit("/", 1)[-1].strip()
                if total.isdigit():
                    out["Content-Length"] = total
                out.pop("Content-Range", None)
                status = 200
            return Response(status_code=status, media_type=media, headers=out)

        async def body():
            sent = 0
            try:
                async for chunk in resp.aiter_bytes(64 * 1024):
                    if time.monotonic() - started >= PREVIEW_TIMEOUT:
                        break
                    remaining = MAX_PREVIEW_BYTES - sent
                    if remaining <= 0:
                        break
                    data = chunk[:remaining]
                    sent += len(data)
                    if data:
                        yield data
                    if len(data) != len(chunk):
                        break
            finally:
                await transfer.close()

        response = _PreviewStreamingResponse(
            body(),
            status_code=status,
            media_type=media,
            headers=out,
            background=BackgroundTask(transfer.close),
        )
        handed_off = True
        return response
    finally:
        if not handed_off:
            await transfer.close()


def _bounded_range(raw: str | None) -> str:
    """Return one upstream byte range capped to the per-response preview budget."""
    if not raw:
        return f"bytes=0-{MAX_PREVIEW_BYTES - 1}"
    if not raw.lower().startswith("bytes=") or "," in raw:
        raise ValueError("仅支持单个字节范围")
    spec = raw.split("=", 1)[1].strip()
    if "-" not in spec:
        raise ValueError("无效的字节范围")
    start_text, end_text = (part.strip() for part in spec.split("-", 1))
    if not start_text:
        if not end_text.isdigit() or int(end_text) <= 0:
            raise ValueError("无效的字节范围")
        return f"bytes=-{min(int(end_text), MAX_PREVIEW_BYTES)}"
    if not start_text.isdigit() or (end_text and not end_text.isdigit()):
        raise ValueError("无效的字节范围")
    start = int(start_text)
    requested_end = int(end_text) if end_text else start + MAX_PREVIEW_BYTES - 1
    if requested_end < start:
        raise ValueError("无效的字节范围")
    return f"bytes={start}-{min(requested_end, start + MAX_PREVIEW_BYTES - 1)}"


def _local_response(path: Path, request: Request, ext: str | None, lease):
    total = path.stat().st_size
    raw = request.headers.get("range")
    media = _media_type(None, path.suffix or ext)
    if request.method == "HEAD" and raw is None:
        lease.release()
        return Response(
            status_code=200,
            media_type=media,
            headers={
                "Accept-Ranges": "bytes",
                "Content-Disposition": "inline",
                "Cache-Control": "no-store",
                "Content-Length": str(total),
            },
        )
    start, end = _local_range(raw, total)
    length = end - start + 1
    partial = raw is not None or start != 0 or end != total - 1
    headers = {
        "Accept-Ranges": "bytes",
        "Content-Disposition": "inline",
        "Cache-Control": "no-store",
        "Content-Length": str(length),
    }
    if partial:
        headers["Content-Range"] = f"bytes {start}-{end}/{total}"
    status = 206 if partial else 200
    if request.method == "HEAD":
        lease.release()
        return Response(status_code=status, media_type=media, headers=headers)

    async def body():
        deadline = time.monotonic() + PREVIEW_TIMEOUT
        remaining = length
        try:
            with path.open("rb") as fh:
                fh.seek(start)
                while remaining > 0 and time.monotonic() < deadline:
                    chunk = fh.read(min(64 * 1024, remaining))
                    if not chunk:
                        break
                    remaining -= len(chunk)
                    yield chunk
        finally:
            lease.release()

    return _PreviewStreamingResponse(
        body(),
        status_code=status,
        media_type=media,
        headers=headers,
        background=BackgroundTask(lease.release),
    )


def _local_range(raw: str | None, total: int) -> tuple[int, int]:
    bounded = _bounded_range(raw)
    spec = bounded.split("=", 1)[1]
    start_text, end_text = spec.split("-", 1)
    if not start_text:
        count = min(int(end_text), total)
        return total - count, total - 1
    start = int(start_text)
    if start >= total:
        raise ValueError("字节范围超出文件大小")
    return start, min(int(end_text), total - 1)
