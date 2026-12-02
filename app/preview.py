"""In-page video preview: reverse-proxy the CDN so the browser can play it."""

from __future__ import annotations

import asyncio
import logging
from pathlib import Path
import time

import httpx
from fastapi import APIRouter, HTTPException, Query, Request
from fastapi.responses import JSONResponse, Response, StreamingResponse
from starlette.background import BackgroundTask

from .config import DOWNLOAD_TIMEOUT, MAX_PREVIEW_BYTES, PREVIEW_TIMEOUT
from .download import _dl_headers
from .jobs import STORE
from .network import ensure_allowed_url, policy_async_client
from .resources import PREVIEW_ADMISSION, PREVIEW_RATE
from .util import is_hls

log = logging.getLogger("video_extractor")

router = APIRouter()

_TIMEOUT = httpx.Timeout(connect=20.0, read=DOWNLOAD_TIMEOUT, write=30.0, pool=20.0)
_LIMITS = httpx.Limits(max_connections=40, max_keepalive_connections=16)
_UNSUPPORTED = {"ok": False, "error": "该格式暂不支持预览"}
_CLIENT: httpx.AsyncClient | None = None


def _get_client() -> httpx.AsyncClient:
    global _CLIENT
    if _CLIENT is None or _CLIENT.is_closed:
        _CLIENT = policy_async_client(follow_redirects=True, timeout=_TIMEOUT, limits=_LIMITS)
    return _CLIENT


async def close_client() -> None:
    global _CLIENT
    if _CLIENT is not None and not _CLIENT.is_closed:
        await _CLIENT.aclose()
    _CLIENT = None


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
    if item.filepath and Path(item.filepath).is_file() and Path(item.filepath).stat().st_size > 0:
        try:
            return _local_response(Path(item.filepath), request, item.ext, lease)
        except ValueError as exc:
            lease.release()
            raise HTTPException(416, str(exc)) from exc
        except BaseException:
            lease.release()
            raise

    extra = item.extra or {}
    target_url = item.direct_url or extra.get("preview_direct_url")
    if not target_url or not str(target_url).startswith("http") or is_hls(target_url):
        lease.release()
        return JSONResponse(_UNSUPPORTED, status_code=415)
    try:
        ensure_allowed_url(str(target_url))
    except ValueError as exc:
        raise HTTPException(403, str(exc)) from exc

    headers = _dl_headers(target_url, item.page_url, extra_headers=extra.get("http_headers"))
    rng = request.headers.get("range")
    if request.method == "HEAD" and not rng:
        # Avoid initiating a full upstream body transfer for HEAD metadata probes.
        headers["Range"] = "bytes=0-0"
    else:
        try:
            headers["Range"] = _bounded_range(rng)
        except ValueError as exc:
            lease.release()
            raise HTTPException(416, str(exc)) from exc

    client = _get_client()
    started = time.monotonic()
    try:
        req = client.build_request("GET", target_url, headers=headers)
        resp = await asyncio.wait_for(client.send(req, stream=True), timeout=PREVIEW_TIMEOUT)
    except Exception as exc:
        lease.release()
        log.warning("preview upstream open failed job=%s err=%s", job, exc)
        raise HTTPException(502, "预览失败") from exc

    if resp.status_code >= 400:
        await resp.aclose()
        lease.release()
        log.warning("preview upstream status=%s job=%s", resp.status_code, job)
        raise HTTPException(502, "预览失败")

    declared = resp.headers.get("content-length")
    if declared and declared.isdigit() and int(declared) > MAX_PREVIEW_BYTES:
        await resp.aclose()
        lease.release()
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
        await resp.aclose()
        lease.release()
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
            await resp.aclose()
            lease.release()

    async def finish() -> None:
        await resp.aclose()
        lease.release()

    return StreamingResponse(
        body(),
        status_code=status,
        media_type=media,
        headers=out,
        background=BackgroundTask(finish),
    )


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

    return StreamingResponse(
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
