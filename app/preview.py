"""In-page video preview: reverse-proxy the CDN so the browser can play it."""

from __future__ import annotations

import asyncio
import logging
from pathlib import Path
import time

import anyio
import httpx
from fastapi import APIRouter, HTTPException, Query, Request
from fastapi.responses import JSONResponse, Response, StreamingResponse
from starlette.background import BackgroundTask

from .config import DOWNLOAD_TIMEOUT, MAX_PREVIEW_BYTES, PREVIEW_TIMEOUT
from .cookies import CookieOpts, httpx_cookie_jar
from .download import _dl_headers
from .jobs import STORE
from .media_content import media_kind
from .network import BlockedUrlError, ensure_allowed_url, policy_async_client
from .resources import PREVIEW_ADMISSION, PREVIEW_RATE
from .util import is_hls

log = logging.getLogger("video_extractor")

router = APIRouter()

_TIMEOUT = httpx.Timeout(connect=20.0, read=DOWNLOAD_TIMEOUT, write=30.0, pool=20.0)
# A per-preview client has one active upstream stream; retain only one idle hop.
_LIMITS = httpx.Limits(max_connections=2, max_keepalive_connections=1)
_UNSUPPORTED = {"ok": False, "error": "该格式暂不支持预览"}
_ACTIVE_PREVIEWS: set[_PreviewTransfer] = set()


def _new_client(opts: CookieOpts) -> httpx.AsyncClient:
    # Each request owns its jar, including cookies received in redirects. Never let
    # an authenticated preview or a CDN's Set-Cookie affect another job/request.
    cookies = httpx.Cookies(httpx_cookie_jar(opts))

    async def apply_cookie_scope(request: httpx.Request) -> None:
        # HTTPX rebuilds redirect cookies without the strict host-only policy.
        # The original jar also preserves same-host path and Secure restrictions.
        request.headers.pop("Cookie", None)
        cookies.set_cookie_header(request)

    return policy_async_client(
        follow_redirects=True,
        timeout=_TIMEOUT,
        limits=_LIMITS,
        cookies=cookies.jar,
        event_hooks={"request": [apply_cookie_scope]},
    )


class _PreviewTransfer:
    """One preview owns its upstream connection and admission lease until closed."""

    def __init__(self, lease) -> None:
        self.lease = lease
        self.client: httpx.AsyncClient | None = None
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
                try:
                    if self.response is not None:
                        await self.response.aclose()
                finally:
                    if self.client is not None:
                        await self.client.aclose()
        finally:
            self.lease.release()
            _ACTIVE_PREVIEWS.discard(self)


_PREVIEW_MEDIA_KINDS = {"mp4", "webm", "flv", "ogg"}
_PREVIEW_SNIFF_BYTES = 4096


def _is_rejected_content_type(content_type: str | None) -> bool:
    mime = (content_type or "").split(";", 1)[0].strip().lower()
    return "html" in mime or "json" in mime or mime.startswith(("text/", "audio/"))


def _is_valid_preview_prefix(prefix: bytes, content_type: str, *, starts_at_zero: bool) -> bool:
    if not prefix or _is_rejected_content_type(content_type):
        return False
    if starts_at_zero:
        return media_kind(prefix, content_type) in _PREVIEW_MEDIA_KINDS
    text = prefix.decode("utf-8", errors="replace").lstrip("\ufeff \t\r\n")
    return not text.startswith(("<", "{", "["))


class _PreviewStreamingResponse(StreamingResponse):
    def __init__(self, *args, validate_prefix: tuple[str, bool] | None = None, **kwargs) -> None:
        super().__init__(*args, **kwargs)
        self._validate_prefix = validate_prefix

    async def __call__(self, scope, receive, send) -> None:
        try:
            if self._validate_prefix is not None:
                upstream_ct, starts_at_zero = self._validate_prefix
                self._validate_prefix = None
                orig_iter = self.body_iterator
                prefix = bytearray()
                valid = False
                try:
                    async for chunk in orig_iter:
                        if not chunk:
                            continue
                        prefix.extend(chunk)
                        if _is_valid_preview_prefix(bytes(prefix), upstream_ct, starts_at_zero=starts_at_zero):
                            valid = True
                            break
                        if len(prefix) >= _PREVIEW_SNIFF_BYTES:
                            break
                except HTTPException as exc:
                    error_resp = JSONResponse({"detail": exc.detail}, status_code=exc.status_code)
                    await error_resp(scope, receive, send)
                    return

                if not valid:
                    error_resp = JSONResponse({"detail": "预览失败：上游未返回有效的视频内容"}, status_code=502)
                    await error_resp(scope, receive, send)
                    return

                buffered = bytes(prefix)

                async def replay():
                    yield buffered
                    async for rest in orig_iter:
                        yield rest

                self.body_iterator = replay()
            await super().__call__(scope, receive, send)
        finally:
            # Background tasks alone are skipped if sending response headers fails
            # or the response is cancelled before its iterator starts.
            if self.background is not None:
                with anyio.CancelScope(shield=True):
                    await self.background()


async def close_client() -> None:
    """Keep the app shutdown hook while closing individually owned previews."""
    await asyncio.gather(*(transfer.close() for transfer in tuple(_ACTIVE_PREVIEWS)), return_exceptions=True)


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
            transfer.client = _new_client(opts)
            req = transfer.client.build_request("GET", target_url, headers=headers)
            transfer.response = await asyncio.wait_for(transfer.client.send(req, stream=True), timeout=PREVIEW_TIMEOUT)
        except BlockedUrlError as exc:
            raise HTTPException(403, str(exc)) from exc
        except Exception as exc:
            log.warning("preview upstream open failed job=%s error_type=%s", job, type(exc).__name__)
            raise HTTPException(502, "预览失败") from exc
        resp = transfer.response

        if resp.status_code >= 400:
            log.warning("preview upstream status=%s job=%s", resp.status_code, job)
            raise HTTPException(502, "预览失败")

        upstream_ct = resp.headers.get("content-type") or ""
        if _is_rejected_content_type(upstream_ct):
            log.warning("preview upstream non-media content-type=%s job=%s", upstream_ct[:48], job)
            raise HTTPException(502, "预览失败：上游未返回有效的视频内容")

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

        starts_at_zero = (
            status == 200
            or not rng
            or headers["Range"].startswith("bytes=0-")
            or (resp.headers.get("content-range") or "").startswith("bytes 0-")
        )

        async def body():
            sent = 0
            checked = False
            prefix = bytearray()
            try:
                async for chunk in resp.aiter_bytes(64 * 1024):
                    if time.monotonic() - started >= PREVIEW_TIMEOUT:
                        break
                    remaining = MAX_PREVIEW_BYTES - sent
                    if remaining <= 0:
                        break
                    data = chunk[:remaining]
                    if not data:
                        continue
                    if not checked:
                        prefix.extend(data)
                        if _is_valid_preview_prefix(bytes(prefix), upstream_ct, starts_at_zero=starts_at_zero):
                            checked = True
                            out_chunk = bytes(prefix)
                            prefix.clear()
                            sent += len(out_chunk)
                            yield out_chunk
                        elif len(prefix) >= _PREVIEW_SNIFF_BYTES:
                            raise HTTPException(502, "预览失败：上游未返回有效的视频内容")
                        if len(data) != len(chunk):
                            break
                        continue
                    sent += len(data)
                    yield data
                    if len(data) != len(chunk):
                        break
                if not checked:
                    raise HTTPException(502, "预览失败：上游未返回有效的视频内容")
            finally:
                await transfer.close()

        response = _PreviewStreamingResponse(
            body(),
            status_code=status,
            media_type=media,
            headers=out,
            background=BackgroundTask(transfer.close),
            validate_prefix=(upstream_ct, starts_at_zero),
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
