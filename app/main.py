"""FastAPI entry: parse / download / health."""

from __future__ import annotations

import asyncio
from contextlib import asynccontextmanager
from contextlib import suppress
import functools
import ipaddress
import logging
import os
from pathlib import Path
import shutil
from urllib.parse import quote

import anyio
import httpx
from fastapi import FastAPI, HTTPException, Query, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, JSONResponse, Response
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field
from starlette.background import BackgroundTask
from starlette.datastructures import Headers
from starlette.exceptions import HTTPException as StarletteHTTPException
from starlette.formparsers import MultiPartException

from .config import (
    BROWSER_CHOICES,
    CLEANUP_INTERVAL,
    DOWNLOAD_RESPONSE_TIMEOUT,
    DOWNLOAD_TIMEOUT,
    MAX_DOWNLOAD_BYTES,
    MAX_PREVIEW_BYTES,
    PREVIEW_TIMEOUT,
    STATIC_DIR,
    get_allowed_hosts,
    parse_host_header,
)
from .cookies import (
    CookieOpts,
    MAX_COOKIE_FILE_BYTES,
    cookie_scope,
    current,
    httpx_cookie_jar,
    resolve_local_path,
    save_uploaded_cookies,
    validate_browser,
)
from .download import DownloadLimitExceeded, DownloadTimedOut, cleanup_job_artifacts, materialize
from .engines import webparser
from .engines.ytdlp import YtDlpEngine
from .extract import engines_status, extract_media, normalize_input
from .jobs import STORE, JobStore
from .network import async_blocked_result_url, ensure_allowed_url
from .preview import ManagedStreamingResponse, _open_upstream, stream_local_file
from .preview import close_client as close_preview_client, router as preview_router
from .redaction import redact_exception, redact_text
from .resources import (
    DOWNLOAD_MATERIALIZE_RATE,
    DOWNLOAD_PREPARE_RATE,
    DOWNLOAD_PROCESS_WORK,
    DOWNLOAD_RATE,
    DOWNLOAD_TRANSFER_ADMISSION,
    EXTRACT_PROCESS_WORK,
    PARSE_ADMISSION,
    PARSE_RATE,
    PREVIEW_ADMISSION,
    PREVIEW_RATE,
    Lease,
    ResourceBusy,
)
from .util import hostname_of, sanitize_filename

from . import __version__, audio, images, media_validation, preview

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
log = logging.getLogger("video_extractor")
# HTTPX INFO includes full signed media URLs.
logging.getLogger("httpx").setLevel(logging.WARNING)

MAX_PARSE_BODY_BYTES = MAX_COOKIE_FILE_BYTES + 64 * 1024
MAX_DOWNLOAD_PREPARE_BODY_BYTES = 4096
_PARSE_INPUT_SLOTS = asyncio.Semaphore(4)


class _ParseBodyTooLarge(MultiPartException):
    pass


class _ParseBodyLimitMiddleware:
    """Bound parse and download-prepare bodies before decoding."""

    def __init__(self, app: FastAPI, max_body_size: int):
        self.app = app
        self.max_body_size = max_body_size

    async def __call__(self, scope, receive, send):
        path = scope.get("path")
        if (
            scope.get("type") != "http"
            or scope.get("method") != "POST"
            or path not in {
                "/api/parse",
                "/api/images",
                "/api/audio",
                "/api/audio/download/prepare",
                "/api/download/prepare",
            }
        ):
            await self.app(scope, receive, send)
            return

        max_body_size = (
            self.max_body_size
            if path in {"/api/parse", "/api/audio"}
            else MAX_DOWNLOAD_PREPARE_BODY_BYTES
        )
        if path == "/api/images":
            max_body_size = 64 * 1024
        for name, value in scope.get("headers", ()):
            if name != b"content-length":
                continue
            try:
                declared_size = int(value)
            except (TypeError, ValueError):
                continue
            if declared_size > max_body_size:
                await _empty_fail("请求体过大", status_code=413)(scope, receive, send)
                return

        received = 0

        async def limited_receive():
            nonlocal received
            message = await receive()
            if message.get("type") == "http.request":
                received += len(message.get("body", b""))
                if received > max_body_size:
                    if path in {"/api/download/prepare", "/api/audio/download/prepare", "/api/images"}:
                        raise HTTPException(413, "请求体过大")
                    raise _ParseBodyTooLarge("请求体过大")
            return message

        try:
            await self.app(scope, limited_receive, send)
        except _ParseBodyTooLarge:
            await _empty_fail("请求体过大", status_code=413)(scope, receive, send)


@asynccontextmanager
async def _lifespan(_app: FastAPI):
    await asyncio.to_thread(STORE.cleanup)
    await asyncio.to_thread(STORE.cleanup_orphans)

    async def cleanup_loop() -> None:
        while True:
            await asyncio.sleep(CLEANUP_INTERVAL)
            _IMAGE_JOBS.cleanup()
            await asyncio.to_thread(_AUDIO_JOBS.cleanup)
            await asyncio.to_thread(STORE.cleanup)
            await asyncio.to_thread(STORE.cleanup_orphans)

    cleanup_task = asyncio.create_task(cleanup_loop(), name="job-cleanup")
    try:
        yield
    finally:
        cleanup_task.cancel()
        with suppress(asyncio.CancelledError):
            await cleanup_task
        await EXTRACT_PROCESS_WORK.close()
        await DOWNLOAD_PROCESS_WORK.close()
        await close_preview_client()
        await images.close_client()
        await media_validation.close_client()
        await webparser.close_client()
        _IMAGE_JOBS.close()
        await anyio.to_thread.run_sync(_AUDIO_JOBS.close)
        await anyio.to_thread.run_sync(STORE.close)
        await asyncio.to_thread(STORE.cleanup_orphans)


app = FastAPI(title="公开视频、音频与图片提取 · video-extractor", version=__version__, docs_url="/api/docs", lifespan=_lifespan)
_TRUSTED_UI_ORIGINS = {
    "http://127.0.0.1:8787",
    "http://localhost:8787",
    "http://[::1]:8787",
}
app.add_middleware(_ParseBodyLimitMiddleware, max_body_size=MAX_PARSE_BODY_BYTES)
app.add_middleware(
    CORSMiddleware,
    allow_origins=sorted(_TRUSTED_UI_ORIGINS),
    allow_methods=["*"],
    allow_headers=["*"],
)
app.include_router(preview_router)


class _TrustedHostMiddleware:
    """Reject requests whose Host header is missing, malformed, or not allowlisted."""

    def __init__(self, app: FastAPI):
        self.app = app

    async def __call__(self, scope, receive, send):
        scope_type = scope.get("type")
        if scope_type not in {"http", "websocket"}:
            await self.app(scope, receive, send)
            return

        host_values = [
            value.decode("latin-1")
            for name, value in scope.get("headers", ())
            if name == b"host"
        ]
        host_name = parse_host_header(host_values[0]) if len(host_values) == 1 else None
        if not host_name or host_name not in get_allowed_hosts():
            if scope_type == "websocket":
                await send({"type": "websocket.close", "code": 1008})
                return
            await JSONResponse({"ok": False, "error": "不允许的 Host"}, status_code=400)(
                scope, receive, send
            )
            return

        await self.app(scope, receive, send)


_CROSS_ORIGIN_GUARDED_PATHS = frozenset(
    {
        "/api/parse",
        "/api/images",
        "/api/audio",
        "/api/audio/download/prepare",
        "/api/audio/download",
        "/api/audio/preview",
        "/api/download",
        "/api/download/prepare",
        "/api/preview",
    }
)


class _CrossOriginWorkMiddleware:
    """Reject cross-origin / cross-site submissions on work endpoints."""

    def __init__(self, app: FastAPI):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope.get("type") != "http" or scope.get("path") not in _CROSS_ORIGIN_GUARDED_PATHS:
            await self.app(scope, receive, send)
            return

        headers = Headers(scope=scope)
        sec_fetch_site = (headers.get("sec-fetch-site") or "").strip().lower()
        if sec_fetch_site == "cross-site":
            await JSONResponse({"ok": False, "error": "不允许跨站提交任务"}, status_code=403)(
                scope, receive, send
            )
            return

        origin = (headers.get("origin") or "").strip().lower()
        host = (headers.get("host") or "").strip()
        host_name = parse_host_header(host)
        allowed_hosts = get_allowed_hosts()
        scheme = scope.get("scheme") or "http"
        same_origin = (
            f"{scheme}://{host.lower()}"
            if host and host_name and host_name in allowed_hosts
            else None
        )
        if origin and origin not in _TRUSTED_UI_ORIGINS and origin != same_origin:
            await JSONResponse({"ok": False, "error": "不允许跨站提交任务"}, status_code=403)(
                scope, receive, send
            )
            return

        await self.app(scope, receive, send)


_DEFAULT_SECURITY_HEADERS: tuple[tuple[bytes, bytes], ...] = (
    (b"x-content-type-options", b"nosniff"),
    (b"x-frame-options", b"DENY"),
    (b"referrer-policy", b"no-referrer"),
)
_STRICT_CSP = (
    b"default-src 'self'; "
    b"script-src 'self'; "
    b"style-src 'self'; "
    b"img-src 'self' https: data: blob:; "
    b"media-src 'self' blob:; "
    b"connect-src 'self'; "
    b"object-src 'none'; "
    b"base-uri 'self'; "
    b"frame-ancestors 'none'"
)
_DOCS_CSP = b"frame-ancestors 'none'"
_DOCS_CSP_EXEMPT_PATHS = frozenset(
    {"/api/docs", "/api/docs/oauth2-redirect", "/docs/oauth2-redirect"}
)


class _SecurityHeadersMiddleware:
    """Inject default HTTP security headers without buffering streaming responses."""

    def __init__(self, app: FastAPI):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope.get("type") != "http":
            await self.app(scope, receive, send)
            return

        path = (scope.get("path") or "").rstrip("/") or "/"
        csp_value = _DOCS_CSP if path in _DOCS_CSP_EXEMPT_PATHS else _STRICT_CSP

        async def send_with_security_headers(message):
            if message.get("type") == "http.response.start":
                headers = list(message.get("headers", ()))
                existing = {name.lower() for name, _ in headers}
                for header_name, header_value in _DEFAULT_SECURITY_HEADERS:
                    if header_name not in existing:
                        headers.append((header_name, header_value))
                        existing.add(header_name)
                if b"content-security-policy" not in existing:
                    headers.append((b"content-security-policy", csp_value))
                message = {**message, "headers": headers}
            await send(message)

        await self.app(scope, receive, send_with_security_headers)


app.add_middleware(_CrossOriginWorkMiddleware)
app.add_middleware(_TrustedHostMiddleware)
app.add_middleware(_SecurityHeadersMiddleware)


class ParseBody(BaseModel):
    url: str = Field(..., min_length=1, max_length=8000)
    cookies_from_browser: str | None = Field(default=None, max_length=80)
    cookies_path: str | None = Field(default=None, max_length=512)


class DownloadPrepareBody(BaseModel):
    job: str = Field(..., min_length=8, max_length=64)


def _unlink_quiet(path: str | None) -> None:
    if not path:
        return
    try:
        Path(path).unlink(missing_ok=True)
    except OSError:
        pass


async def _unlink_uploaded(path: str | None) -> None:
    if path:
        await anyio.to_thread.run_sync(_unlink_quiet, path)


async def _store_create(**kwargs):
    if hasattr(STORE, "create_with_evicted") and "create" not in STORE.__dict__:
        job, evicted = STORE.create_with_evicted(**kwargs)
        if evicted:
            await anyio.to_thread.run_sync(STORE.cleanup_jobs, evicted)
        return job
    return await anyio.to_thread.run_sync(functools.partial(STORE.create, **kwargs))


async def _store_get(job_id: str):
    if hasattr(STORE, "get_with_expired") and "get" not in STORE.__dict__:
        item, expired = STORE.get_with_expired(job_id)
        if expired is not None:
            await anyio.to_thread.run_sync(STORE.cleanup_jobs, [expired])
        return item
    return await anyio.to_thread.run_sync(STORE.get, job_id)


def _empty_fail(
    error: str,
    *,
    needs_cookie: bool = False,
    hint: str | None = None,
    platform=None,
    status_code: int = 200,
):
    body = {
        "ok": False,
        "error": error,
        "needs_cookie": needs_cookie,
        "title": None,
        "ext": None,
        "filesize": None,
        "thumbnail": None,
        "extractor": None,
        "platform": platform,
        "download_url": None,
        "direct_url": None,
        "preview_url": None,
    }
    if hint:
        body["hint"] = hint
    return JSONResponse(body, status_code=status_code)


_REMOTE_LOCAL_COOKIE_ERROR = "仅本机回环请求允许使用本机 cookies 路径或浏览器 cookies"


def _principal(request: Request) -> str:
    return request.client.host if request.client else "local"


def _is_loopback_client(request: Request) -> bool:
    """Require an unforwarded loopback peer and allow proxy operators to opt out."""
    if os.environ.get("VIDEO_EXTRACTOR_DISABLE_LOCAL_COOKIE_OPTIONS", "").lower() in {"1", "true", "yes"}:
        return False
    # ASGI servers may rewrite client addresses from forwarding metadata.
    if any(name in request.headers for name in ("forwarded", "x-forwarded-for", "x-real-ip", "x-forwarded-host", "x-forwarded-proto")):
        return False
    client = request.client
    if client is None or not client.host:
        return False
    try:
        ip = ipaddress.ip_address(client.host.strip())
    except ValueError:
        return False
    if ip.is_loopback:
        return True
    mapped = getattr(ip, "ipv4_mapped", None)
    return bool(mapped is not None and mapped.is_loopback)


def _merge_cookie_opts(
    *,
    cookies_from_browser: str | None,
    cookies_path: str | None,
    uploaded: str | None,
    is_local: bool = False,
) -> CookieOpts:
    req_browser = (cookies_from_browser or "").strip()
    req_path = (cookies_path or "").strip()
    if not is_local and (req_browser or req_path):
        raise PermissionError(_REMOTE_LOCAL_COOKIE_ERROR)
    env = CookieOpts.from_env()
    browser = req_browser or env.cookies_from_browser
    if browser:
        err = validate_browser(browser)
        if err:
            raise ValueError(err)
    path = uploaded or req_path or env.cookiefile
    if req_path and not uploaded:
        path = resolve_local_path(req_path)
    return CookieOpts(cookiefile=path, cookies_from_browser=browser)


async def _parse_core(url_text: str, opts: CookieOpts, uploaded_path: str | None = None):
    url, err = normalize_input(url_text)
    if err:
        await _unlink_uploaded(uploaded_path)
        return _empty_fail(err)
    with cookie_scope(opts):
        result = await extract_media(url)
    if not result.get("ok"):
        await _unlink_uploaded(uploaded_path)
        return _empty_fail(
            redact_text(result.get("error") or "解析失败", max_len=400),
            needs_cookie=bool(result.get("needs_cookie")),
            hint=result.get("hint"),
            platform=result.get("platform"),
            status_code=429 if result.get("busy") else 200,
        )
    if result.get("_url_policy_checked") is not True:
        violation = await async_blocked_result_url(result)
        if violation:
            _, blocked = violation
            await _unlink_uploaded(uploaded_path)
            return _empty_fail(f"不支持会员/DRM 平台：{blocked}")
    preview_available = result.get("preview_available") is True
    job = await _store_create(
        page_url=result.get("page_url") or url,
        title=result.get("title") or "video",
        ext=result.get("ext") or "mp4",
        filesize=result.get("filesize"),
        thumbnail=result.get("thumbnail"),
        extractor=result.get("extractor") or "yt-dlp",
        platform=result.get("platform") or hostname_of(url),
        direct_url=result.get("direct_url"),
        needs_merge=bool(result.get("needs_merge")),
        extra={
            "cookiefile": opts.cookiefile,
            "cookies_from_browser": opts.cookies_from_browser,
            "uploaded_cookiefile": uploaded_path,
            "preview_direct_url": result.get("preview_direct_url"),
            "http_headers": result.get("http_headers") or {},
            "preview_http_headers": result.get("preview_http_headers"),
            "preview_available": preview_available,
            "media_verification": result.get("media_verification"),
        },
    )
    return {
        "ok": True,
        "title": job.title,
        "ext": job.ext,
        "filesize": job.filesize,
        "thumbnail": job.thumbnail,
        "extractor": job.extractor,
        "platform": job.platform,
        "download_url": f"/api/download?job={job.id}",
        "direct_url": job.direct_url,
        "preview_url": f"/api/preview?job={job.id}" if preview_available else None,
        "preview_available": preview_available,
        "media_verification": result.get("media_verification", "unverified"),
        "media_warning": result.get("media_warning"),
        "needs_merge": job.needs_merge,
        "job": job.id,
    }


def _health_payload() -> dict:
    env = CookieOpts.from_env()
    return {
        "ok": True,
        "ffmpeg": bool(shutil.which("ffmpeg")),
        "engines": engines_status(),
        "cookies": {
            "file_configured": bool(env.cookiefile),
            "browser_configured": bool(env.cookies_from_browser),
            "browsers": list(BROWSER_CHOICES),
        },
    }


@app.get("/api/health")
async def health():
    return await anyio.to_thread.run_sync(_health_payload)


@app.get("/api/engines")
async def engines():
    return {"engines": await anyio.to_thread.run_sync(engines_status)}


async def _parse_request(request: Request):
    ctype = (request.headers.get("content-type") or "").lower()
    is_local = _is_loopback_client(request)
    uploaded_path: str | None = None
    try:
        if _PARSE_INPUT_SLOTS.locked():
            return _empty_fail("请求过多，请稍后重试", status_code=429)
        await _PARSE_INPUT_SLOTS.acquire()
        try:
            if "multipart/form-data" in ctype:
                try:
                    form = await request.form()
                except StarletteHTTPException as exc:
                    if exc.status_code == 400 and exc.detail == "请求体过大":
                        raise _ParseBodyTooLarge("请求体过大") from exc
                    raise
                try:
                    url_text = str(form.get("url") or "")
                    browser = str(form.get("cookies_from_browser") or "") or None
                    path = str(form.get("cookies_path") or "") or None
                    upload = form.get("cookies_file")
                    if upload is not None and hasattr(upload, "read"):
                        data = await upload.read(MAX_COOKIE_FILE_BYTES + 1)
                        if data:
                            uploaded_path = await anyio.to_thread.run_sync(save_uploaded_cookies, data)
                finally:
                    await form.close()
                opts = await anyio.to_thread.run_sync(
                    functools.partial(
                        _merge_cookie_opts,
                        cookies_from_browser=browser,
                        cookies_path=path,
                        uploaded=uploaded_path,
                        is_local=is_local,
                    )
                )
            else:
                body = ParseBody.model_validate(await request.json())
                url_text = body.url
                opts = await anyio.to_thread.run_sync(
                    functools.partial(
                        _merge_cookie_opts,
                        cookies_from_browser=body.cookies_from_browser,
                        cookies_path=body.cookies_path,
                        uploaded=None,
                        is_local=is_local,
                    )
                )
        finally:
            _PARSE_INPUT_SLOTS.release()
        return await _parse_core(
            url_text,
            opts,
            uploaded_path=uploaded_path,
        )
    except PermissionError as exc:
        await _unlink_uploaded(uploaded_path)
        return _empty_fail(redact_text(str(exc), max_len=400), status_code=403)
    except ValueError as exc:
        await _unlink_uploaded(uploaded_path)
        return _empty_fail(redact_text(str(exc), max_len=400))


@app.post("/api/parse")
async def parse(request: Request):
    if not PARSE_RATE.allow(_principal(request)):
        return _empty_fail("请求过于频繁，请稍后重试", status_code=429)
    lease = PARSE_ADMISSION.try_acquire()
    if lease is None:
        return _empty_fail("服务繁忙，请稍后重试", status_code=429)
    try:
        return await _parse_request(request)
    finally:
        lease.release()


# A gallery is one short-lived job. Keep it out of the video store so an
# image ID can never be passed to a cookie-aware video engine or downloader.
_IMAGE_JOBS = JobStore(max_jobs=48, ttl=900)


class ImageBody(BaseModel):
    url: str = Field(..., min_length=1, max_length=8000)


@app.post("/api/images")
async def parse_images(request: Request, body: ImageBody):
    if not PARSE_RATE.allow(_principal(request)):
        return _empty_fail("请求过于频繁，请稍后重试", status_code=429)
    lease = PARSE_ADMISSION.try_acquire()
    if lease is None:
        return _empty_fail("服务繁忙，请稍后重试", status_code=429)
    try:
        url, err = normalize_input(body.url)
        if err:
            return _empty_fail(err)
        # A terminal slash on a directory URL affects relative image paths.
        if body.url.strip() == url + "/":
            url += "/"
        source, urls = await images.discover_images(url)
        if not urls:
            return _empty_fail("页面未提供可用的公开图片，请尝试图片直链")
        job = _IMAGE_JOBS.create(
            page_url=url, title="image", ext="", thumbnail=None, direct_url=None,
            extractor=source, platform=hostname_of(url), filesize=None, extra={"urls": urls},
        )
        return {
            "ok": True,
            "media_type": "image",
            "source": source,
            "images": [
                {"index": i, "download_url": f"/api/images?job={job.id}&index={i}"}
                for i in range(1, len(urls) + 1)
            ],
        }
    except (ValueError, OSError, httpx.HTTPError, httpx.InvalidURL, TimeoutError):
        return _empty_fail("无法读取公开图片或图文页面，请检查链接、格式及访问权限")
    finally:
        lease.release()


class _ImageStreamingResponse(ManagedStreamingResponse):
    """Stream a validated spooled image while bounding total transfer duration."""

    async def __call__(self, scope, receive, send) -> None:
        with anyio.fail_after(DOWNLOAD_RESPONSE_TIMEOUT):
            await super().__call__(scope, receive, send)


async def _cleanup_spooled_image(image: images.SpooledImage, lease: Lease) -> None:
    with anyio.CancelScope(shield=True):
        try:
            await image.aclose()
        finally:
            lease.release()


async def _stream_spooled_image(image: images.SpooledImage, lease: Lease):
    try:
        while True:
            chunk = await image.aread_chunk(images.STREAM_CHUNK_BYTES)
            if not chunk:
                break
            yield chunk
    finally:
        await _cleanup_spooled_image(image, lease)


@app.get("/api/images", response_class=Response, responses={
    200: {"content": {mime: {"schema": {"type": "string", "format": "binary"}} for mime in images.EXTENSIONS}}
})
async def get_image(
    request: Request,
    job: str = Query(..., min_length=32, max_length=32),
    index: int = Query(..., ge=1, le=images.MAX_IMAGES),
):
    if not PREVIEW_RATE.allow(_principal(request)):
        raise HTTPException(429, "请求过于频繁，请稍后重试")
    item = _IMAGE_JOBS.get(job)
    if not item or index > len(item.extra["urls"]):
        raise HTTPException(404, "图片不存在或已过期，请重新提取")
    lease = DOWNLOAD_TRANSFER_ADMISSION.try_acquire()
    if lease is None:
        raise HTTPException(429, "下载连接过多，请稍后重试")
    spooled: images.SpooledImage | None = None
    try:
        spooled = await images.fetch_spooled(item.extra["urls"][index - 1])
        filename = f"image-{index:02d}.{images.EXTENSIONS[spooled.mime]}"
        return _ImageStreamingResponse(
            _stream_spooled_image(spooled, lease),
            media_type=spooled.mime,
            headers={
                "Content-Disposition": f'attachment; filename="{filename}"',
                "Cache-Control": "private, no-store",
                "Content-Length": str(spooled.size),
            },
            background=BackgroundTask(_cleanup_spooled_image, spooled, lease),
        )
    except (ValueError, OSError, httpx.HTTPError, httpx.InvalidURL, TimeoutError) as exc:
        if spooled is not None:
            await _cleanup_spooled_image(spooled, lease)
        else:
            lease.release()
        raise HTTPException(502, "图片无法读取、格式不符或超过 16 MiB") from exc
    except BaseException:
        if spooled is not None:
            await _cleanup_spooled_image(spooled, lease)
        else:
            lease.release()
        raise


# Separate short-lived job store for extracted audio jobs so audio IDs cannot be
# confused with video or image job endpoints.
_AUDIO_JOBS = JobStore(max_jobs=48, ttl=900)


class AudioBody(BaseModel):
    url: str = Field(..., min_length=1, max_length=8000)
    format: str = Field(default="original", max_length=16)
    cookies_from_browser: str | None = Field(default=None, max_length=80)
    cookies_path: str | None = Field(default=None, max_length=512)


def _extract_audio_worker(url: str, target_format: str) -> dict:
    direct = audio.probe_direct_audio(url)
    if direct is not None:
        return direct
    if audio._is_direct_audio_url(url):
        return {"ok": False, "error": "无法读取该直链音频，请确认链接可公开访问且为有效音频文件"}
    return YtDlpEngine().extract_audio(url, target_format=target_format)


async def _parse_audio_request(request: Request):
    ctype = (request.headers.get("content-type") or "").lower()
    is_local = _is_loopback_client(request)
    uploaded_path: str | None = None
    try:
        if _PARSE_INPUT_SLOTS.locked():
            return _empty_fail("请求过多，请稍后重试", status_code=429)
        await _PARSE_INPUT_SLOTS.acquire()
        try:
            if "multipart/form-data" in ctype:
                try:
                    form = await request.form()
                except StarletteHTTPException as exc:
                    if exc.status_code == 400 and exc.detail == "请求体过大":
                        raise _ParseBodyTooLarge("请求体过大") from exc
                    raise
                try:
                    url_text = str(form.get("url") or "")
                    target_format = audio.normalize_audio_format(str(form.get("format") or "original"))
                    browser = str(form.get("cookies_from_browser") or "") or None
                    path = str(form.get("cookies_path") or "") or None
                    upload = form.get("cookies_file")
                    if upload is not None and hasattr(upload, "read"):
                        data = await upload.read(MAX_COOKIE_FILE_BYTES + 1)
                        if data:
                            uploaded_path = await anyio.to_thread.run_sync(save_uploaded_cookies, data)
                finally:
                    await form.close()
                opts = await anyio.to_thread.run_sync(
                    functools.partial(
                        _merge_cookie_opts,
                        cookies_from_browser=browser,
                        cookies_path=path,
                        uploaded=uploaded_path,
                        is_local=is_local,
                    )
                )
            else:
                body = AudioBody.model_validate(await request.json())
                url_text = body.url
                target_format = audio.normalize_audio_format(body.format)
                opts = await anyio.to_thread.run_sync(
                    functools.partial(
                        _merge_cookie_opts,
                        cookies_from_browser=body.cookies_from_browser,
                        cookies_path=body.cookies_path,
                        uploaded=None,
                        is_local=is_local,
                    )
                )
        finally:
            _PARSE_INPUT_SLOTS.release()

        url, err = normalize_input(url_text)
        if err:
            await _unlink_uploaded(uploaded_path)
            return _empty_fail(err)

        try:
            result = await EXTRACT_PROCESS_WORK.run(
                _extract_audio_worker,
                url,
                target_format,
                timeout=35.0,
                cookie_opts=opts,
            )
        except ResourceBusy as exc:
            await _unlink_uploaded(uploaded_path)
            return _empty_fail(str(exc), status_code=429)
        except asyncio.TimeoutError:
            await _unlink_uploaded(uploaded_path)
            return _empty_fail("音频解析超时，请稍后重试")
        except Exception as exc:
            await _unlink_uploaded(uploaded_path)
            log.warning("audio parse failed error_type=%s", redact_exception(exc))
            return _empty_fail("音频解析失败，请检查链接是否可公开访问")

        if not result.get("ok"):
            await _unlink_uploaded(uploaded_path)
            return _empty_fail(
                redact_text(result.get("error") or "未找到可提取的音频", max_len=400),
                needs_cookie=bool(result.get("needs_cookie")),
                platform=result.get("platform"),
            )
        if result.get("_url_policy_checked") is not True:
            violation = await async_blocked_result_url(result)
            if violation:
                _, blocked = violation
                await _unlink_uploaded(uploaded_path)
                return _empty_fail(f"不支持会员/DRM 平台：{blocked}")

        has_ffmpeg = audio.ffmpeg_available()
        needs_ffmpeg = bool(result.get("needs_ffmpeg"))
        preview_available = bool(result.get("preview_available"))
        audio_job, evicted = _AUDIO_JOBS.create_with_evicted(
            page_url=result.get("page_url") or url,
            title=result.get("title") or "audio",
            ext=result.get("ext") or "m4a",
            filesize=result.get("filesize"),
            thumbnail=result.get("thumbnail"),
            extractor=result.get("extractor") or "yt-dlp",
            platform=result.get("platform") or hostname_of(url),
            direct_url=result.get("direct_url"),
            needs_merge=False,
            extra={
                "cookiefile": opts.cookiefile,
                "cookies_from_browser": opts.cookies_from_browser,
                "uploaded_cookiefile": uploaded_path,
                "http_headers": result.get("http_headers") or {},
                "source_ext": result.get("source_ext") or result.get("ext") or "m4a",
                "audio_only": bool(result.get("audio_only")),
                "needs_ffmpeg": needs_ffmpeg,
                "requested_format": target_format,
                "preview_available": preview_available,
            },
        )
        if evicted:
            await anyio.to_thread.run_sync(_AUDIO_JOBS.cleanup_jobs, evicted)

        hint = None
        if needs_ffmpeg and not has_ffmpeg:
            if target_format == "mp3":
                hint = "当前环境未安装 ffmpeg，无法转码为 MP3；请改选「原声直出」"
            else:
                hint = "该平台仅提供音视频混合流，当前环境未安装 ffmpeg，暂无法剥离纯音频"
        elif not preview_available:
            hint = "当前音频流不支持网页内直接预览，可直接点击下载"

        return {
            "ok": True,
            "media_type": "audio",
            "job": audio_job.id,
            "title": audio_job.title,
            "ext": audio_job.ext,
            "source_ext": audio_job.extra["source_ext"],
            "format": target_format,
            "audio_only": bool(result.get("audio_only")),
            "needs_ffmpeg": needs_ffmpeg,
            "ffmpeg_available": has_ffmpeg,
            "filesize": audio_job.filesize,
            "thumbnail": audio_job.thumbnail,
            "extractor": audio_job.extractor,
            "platform": audio_job.platform,
            "direct_url": audio_job.direct_url,
            "download_url": f"/api/audio/download?job={audio_job.id}",
            "download_prepare_url": "/api/audio/download/prepare",
            "preview_url": f"/api/audio/preview?job={audio_job.id}" if preview_available else None,
            "hint": hint,
        }
    except PermissionError as exc:
        await _unlink_uploaded(uploaded_path)
        return _empty_fail(redact_text(str(exc), max_len=400), status_code=403)
    except ValueError as exc:
        await _unlink_uploaded(uploaded_path)
        return _empty_fail(redact_text(str(exc), max_len=400))


@app.post("/api/audio")
async def parse_audio(request: Request):
    if not PARSE_RATE.allow(_principal(request)):
        return _empty_fail("请求过于频繁，请稍后重试", status_code=429)
    lease = PARSE_ADMISSION.try_acquire()
    if lease is None:
        return _empty_fail("服务繁忙，请稍后重试", status_code=429)
    try:
        return await _parse_audio_request(request)
    finally:
        lease.release()


@app.get("/api/audio/preview")
async def preview_audio(request: Request, job: str = Query(..., min_length=8, max_length=64)):
    if not PREVIEW_RATE.allow(_principal(request)):
        raise HTTPException(429, "请求过于频繁，请稍后重试")
    item, expired = _AUDIO_JOBS.get_with_expired(job)
    if expired is not None:
        await anyio.to_thread.run_sync(_AUDIO_JOBS.cleanup_jobs, [expired])
    if item is None:
        raise HTTPException(404, "音频任务不存在或已过期，请重新提取")
    extra = item.extra or {}
    if not extra.get("preview_available") or not item.direct_url:
        raise HTTPException(404, "当前音频不支持在线预览")
    lease = PREVIEW_ADMISSION.try_acquire()
    if lease is None:
        raise HTTPException(429, "预览连接过多，请稍后重试")
    transfer = preview._PreviewTransfer(lease)
    try:
        opts = CookieOpts(
            cookiefile=extra.get("cookiefile"),
            cookies_from_browser=extra.get("cookies_from_browser"),
        )
        if not opts.configured():
            opts = await anyio.to_thread.run_sync(current)
        await anyio.to_thread.run_sync(ensure_allowed_url, item.direct_url)
        headers = audio._dl_headers(item.direct_url, item.page_url, extra.get("http_headers"))
        raw_range = request.headers.get("range")
        if raw_range:
            headers["Range"] = raw_range
        headers["Accept-Encoding"] = "identity"
        if opts.cookiefile:
            jar = await anyio.to_thread.run_sync(httpx_cookie_jar, opts)
        else:
            jar = httpx_cookie_jar(CookieOpts())
        cookies = httpx.Cookies(jar)
        client = preview._get_client()
        resp = await asyncio.wait_for(
            _open_upstream(client, item.direct_url, headers, cookies),
            timeout=PREVIEW_TIMEOUT,
        )
        if resp is not None:
            await transfer.attach_response(resp)
        if resp is None or resp.status_code not in {200, 206}:
            raise HTTPException(502, "音频源返回异常状态")
        chunks = resp.aiter_bytes(64 * 1024)
        first = await anext(chunks, b"")
        if not first:
            raise HTTPException(502, "音频源返回空内容")
        kind = audio.audio_kind(
            first[:4096],
            resp.headers.get("content-type", ""),
            allow_video_container=bool(extra.get("audio_only")) and item.extractor != "direct-audio",
        )
        if kind not in set(audio.AUDIO_EXTENSIONS) | {"webm"}:
            raise HTTPException(502, "音频源未返回受支持的音频内容")
        resp_headers = {"Accept-Ranges": resp.headers.get("accept-ranges") or "bytes"}
        for name in ("content-length", "content-range"):
            val = resp.headers.get(name)
            if val:
                resp_headers[name.title()] = val
        media_type = audio.audio_mime_for(extra.get("source_ext") or item.ext)

        async def _stream():
            sent = 0
            try:
                sent += len(first)
                if sent > MAX_PREVIEW_BYTES:
                    return
                yield first
                async for chunk in chunks:
                    sent += len(chunk)
                    if sent > MAX_PREVIEW_BYTES:
                        break
                    yield chunk
            finally:
                with anyio.CancelScope(shield=True):
                    try:
                        await chunks.aclose()
                    finally:
                        await transfer.close()

        return ManagedStreamingResponse(
            _stream(),
            status_code=resp.status_code,
            media_type=media_type,
            headers=resp_headers,
            # A disconnect while sending headers can precede any iteration of _stream.
            background=BackgroundTask(transfer.close),
        )
    except BaseException as exc:
        # No streaming response owns the slot yet, including during cookie setup.
        with suppress(Exception):
            await transfer.close()
        if isinstance(exc, HTTPException) or not isinstance(exc, Exception):
            raise
        raise HTTPException(502, "音频预览失败") from None


async def _materialize_audio_item(item, principal: str) -> Path:
    cached = await anyio.to_thread.run_sync(_cached_download_path, item)
    if cached is not None:
        return cached
    if not DOWNLOAD_MATERIALIZE_RATE.allow(principal):
        raise HTTPException(429, "准备下载请求过于频繁，请稍后重试")
    extra = item.extra or {}
    opts = CookieOpts(
        cookiefile=extra.get("cookiefile"),
        cookies_from_browser=extra.get("cookies_from_browser"),
    )
    if not opts.configured():
        opts = await anyio.to_thread.run_sync(current)
    try:
        path = await DOWNLOAD_PROCESS_WORK.run(
            audio.materialize_audio,
            item,
            timeout=DOWNLOAD_TIMEOUT + 30.0,
            cookie_opts=opts,
        )
        path = Path(path)
        item.ext = path.suffix.lstrip(".").lower() or item.ext
        _AUDIO_JOBS.set_path(item.id, path)
        return path
    except ResourceBusy as exc:
        raise HTTPException(429, str(exc)) from exc
    except asyncio.TimeoutError as exc:
        await anyio.to_thread.run_sync(audio.cleanup_audio_artifacts, item)
        raise HTTPException(504, "音频下载超时") from exc
    except Exception as exc:
        await anyio.to_thread.run_sync(audio.cleanup_audio_artifacts, item)
        msg = str(exc)
        if "ffmpeg" in msg.lower() or "未安装" in msg:
            raise HTTPException(400, redact_text(msg, max_len=240)) from exc
        if "超时" in msg:
            raise HTTPException(504, "音频下载超时") from exc
        if "文件过大" in msg or "容量上限" in msg or "空间不足" in msg:
            raise HTTPException(502, "音频下载失败：文件过大或存储空间不足") from exc
        log.warning("audio download failed job=%s error_type=%s", item.id, redact_exception(exc))
        raise HTTPException(502, "音频下载失败") from exc


@app.post("/api/audio/download/prepare")
async def audio_download_prepare(
    request: Request,
    body: DownloadPrepareBody | None = None,
    job: str | None = Query(default=None, min_length=8, max_length=64),
):
    job_id = body.job if body is not None else job
    if not job_id:
        raise HTTPException(422, "缺少有效的任务 ID")
    principal = _principal(request)
    if not DOWNLOAD_PREPARE_RATE.allow(principal):
        raise HTTPException(429, "请求过于频繁，请稍后重试")
    item, expired = _AUDIO_JOBS.get_with_expired(job_id)
    if expired is not None:
        await anyio.to_thread.run_sync(_AUDIO_JOBS.cleanup_jobs, [expired])
    if item is None:
        raise HTTPException(404, "音频任务不存在或已过期，请重新提取")
    transfer_lease = DOWNLOAD_TRANSFER_ADMISSION.try_acquire()
    if transfer_lease is None:
        raise HTTPException(429, "下载连接过多，请稍后重试")
    try:
        path = await _materialize_audio_item(item, principal)
        filename = sanitize_filename(item.title) + "." + (path.suffix.lstrip(".") or item.ext or "m4a")
        filesize = (await anyio.to_thread.run_sync(path.stat)).st_size
        if filesize <= 0 or filesize > MAX_DOWNLOAD_BYTES:
            raise HTTPException(502, "音频文件大小无效")
        return {
            "ok": True,
            "download_url": f"/api/audio/download?job={item.id}",
            "filename": filename,
            "filesize": filesize,
        }
    finally:
        transfer_lease.release()


@app.get("/api/audio/download")
async def audio_download(request: Request, job: str = Query(..., min_length=8, max_length=64)):
    principal = _principal(request)
    if not DOWNLOAD_RATE.allow(principal):
        raise HTTPException(429, "请求过于频繁，请稍后重试")
    item, expired = _AUDIO_JOBS.get_with_expired(job)
    if expired is not None:
        await anyio.to_thread.run_sync(_AUDIO_JOBS.cleanup_jobs, [expired])
    if item is None:
        raise HTTPException(404, "音频任务不存在或已过期，请重新提取")
    transfer_lease = DOWNLOAD_TRANSFER_ADMISSION.try_acquire()
    if transfer_lease is None:
        raise HTTPException(429, "下载连接过多，请稍后重试")
    try:
        path = await _materialize_audio_item(item, principal)
    except BaseException:
        transfer_lease.release()
        raise
    filename = sanitize_filename(item.title) + "." + (path.suffix.lstrip(".") or item.ext or "m4a")
    try:
        return await _download_response(path, filename, request.headers.get("range"), transfer_lease)
    except BaseException:
        transfer_lease.release()
        raise


def _cached_download_path(item) -> Path | None:
    if not item.filepath:
        return None
    path = Path(item.filepath)
    try:
        if path.is_file() and 0 < path.stat().st_size <= MAX_DOWNLOAD_BYTES:
            return path
    except OSError:
        return None
    return None


async def _materialize_download_item(item, principal: str) -> Path:
    cached = await anyio.to_thread.run_sync(_cached_download_path, item)
    if cached is not None:
        return cached
    # Both endpoints share the existing upstream work budget, and cached transfers have their own limit.
    if not DOWNLOAD_MATERIALIZE_RATE.allow(principal):
        raise HTTPException(429, "准备下载请求过于频繁，请稍后重试")
    extra = item.extra or {}
    opts = CookieOpts(
        cookiefile=extra.get("cookiefile"),
        cookies_from_browser=extra.get("cookies_from_browser"),
    )
    if not opts.configured():
        opts = await anyio.to_thread.run_sync(current)
    try:
        path = await DOWNLOAD_PROCESS_WORK.run(
            materialize,
            item,
            timeout=DOWNLOAD_TIMEOUT + 5.0,
            cookie_opts=opts,
        )
        path = Path(path)
        STORE.set_path(item.id, path)
        return path
    except ResourceBusy as exc:
        raise HTTPException(429, str(exc)) from exc
    except asyncio.TimeoutError as exc:
        await anyio.to_thread.run_sync(cleanup_job_artifacts, item)
        raise HTTPException(504, "下载超时") from exc
    except asyncio.CancelledError:
        with anyio.CancelScope(shield=True):
            await anyio.to_thread.run_sync(cleanup_job_artifacts, item)
        raise
    except DownloadTimedOut as exc:
        await anyio.to_thread.run_sync(cleanup_job_artifacts, item)
        log.warning("download timed out job=%s error_type=%s", item.id, redact_exception(exc))
        raise HTTPException(504, "下载超时") from exc
    except DownloadLimitExceeded as exc:
        await anyio.to_thread.run_sync(cleanup_job_artifacts, item)
        log.warning("download limit exceeded job=%s error_type=%s", item.id, redact_exception(exc))
        raise HTTPException(502, "下载失败：文件过大或存储空间不足") from exc
    except Exception as exc:
        await anyio.to_thread.run_sync(cleanup_job_artifacts, item)
        msg = str(exc)
        if msg.startswith("DownloadTimedOut:") or "下载超时" in msg:
            log.warning("download timed out job=%s error_type=%s", item.id, redact_exception(exc))
            raise HTTPException(504, "下载超时") from exc
        if msg.startswith("DownloadLimitExceeded:") or "文件过大" in msg or "容量上限" in msg or "空间不足" in msg:
            log.warning("download limit exceeded job=%s error_type=%s", item.id, redact_exception(exc))
            raise HTTPException(502, "下载失败：文件过大或存储空间不足") from exc
        if msg.startswith("ResourceBusy:"):
            log.warning("download busy job=%s error_type=%s", item.id, redact_exception(exc))
            raise HTTPException(429, "服务繁忙，请稍后重试") from exc
        log.warning("download failed job=%s error_type=%s", item.id, redact_exception(exc))
        raise HTTPException(502, "下载失败") from exc


@app.post("/api/download/prepare")
async def download_prepare(
    request: Request,
    body: DownloadPrepareBody | None = None,
    job: str | None = Query(default=None, min_length=8, max_length=64),
):
    job_id = body.job if body is not None else job
    if not job_id:
        raise HTTPException(422, "缺少有效的任务 ID")
    principal = _principal(request)
    if not DOWNLOAD_PREPARE_RATE.allow(principal):
        raise HTTPException(429, "请求过于频繁，请稍后重试")
    item = await _store_get(job_id)
    if item is None:
        raise HTTPException(404, "任务不存在或已过期，请重新解析")
    transfer_lease = DOWNLOAD_TRANSFER_ADMISSION.try_acquire()
    if transfer_lease is None:
        raise HTTPException(429, "下载连接过多，请稍后重试")
    try:
        path = await _materialize_download_item(item, principal)
        filename = sanitize_filename(item.title) + "." + (path.suffix.lstrip(".") or item.ext or "mp4")
        try:
            filesize = (await anyio.to_thread.run_sync(path.stat)).st_size
        except OSError as exc:
            raise HTTPException(502, "下载文件不可用，请重试或重新解析") from exc
        if filesize <= 0 or filesize > MAX_DOWNLOAD_BYTES:
            raise HTTPException(502, "下载文件大小无效")
        return {
            "ok": True,
            "download_url": f"/api/download?job={item.id}",
            "filename": filename,
            "filesize": filesize,
        }
    finally:
        transfer_lease.release()


@app.get("/api/download")
async def download(request: Request, job: str = Query(..., min_length=8, max_length=64)):
    principal = _principal(request)
    if not DOWNLOAD_RATE.allow(principal):
        raise HTTPException(429, "请求过于频繁，请稍后重试")
    item = await _store_get(job)
    if item is None:
        raise HTTPException(404, "任务不存在或已过期，请重新解析")
    transfer_lease = DOWNLOAD_TRANSFER_ADMISSION.try_acquire()
    if transfer_lease is None:
        raise HTTPException(429, "下载连接过多，请稍后重试")
    try:
        path = await _materialize_download_item(item, principal)
    except BaseException:
        transfer_lease.release()
        raise
    filename = sanitize_filename(item.title) + "." + (path.suffix.lstrip(".") or item.ext or "mp4")
    try:
        return await _download_response(path, filename, request.headers.get("range"), transfer_lease)
    except ValueError as exc:
        transfer_lease.release()
        raise HTTPException(416, str(exc)) from exc
    except BaseException:
        transfer_lease.release()
        raise


async def _download_response(path: Path, filename: str, raw_range: str | None, lease):
    total = (await anyio.to_thread.run_sync(path.stat)).st_size
    if total <= 0 or total > MAX_DOWNLOAD_BYTES:
        raise ValueError("下载文件大小无效")
    try:
        start, end = _download_range(raw_range, total)
    except ValueError as exc:
        raise HTTPException(416, str(exc), headers={"Content-Range": f"bytes */{total}"}) from exc
    length = end - start + 1
    partial = raw_range is not None
    headers = {
        "Accept-Ranges": "bytes",
        "Content-Disposition": f"attachment; filename*=UTF-8''{quote(filename)}",
        "Content-Length": str(length),
    }
    if partial:
        headers["Content-Range"] = f"bytes {start}-{end}/{total}"
    ext = path.suffix.lower()
    if ext in {".mp4", ".m4v"}:
        media = "video/mp4"
    elif ext.lstrip(".") in audio.AUDIO_CONTENT_TYPES:
        media = audio.audio_mime_for(ext)
    else:
        media = "application/octet-stream"

    return ManagedStreamingResponse(
        stream_local_file(path, start, length, DOWNLOAD_RESPONSE_TIMEOUT, lease),
        status_code=206 if partial else 200,
        media_type=media,
        headers=headers,
        background=BackgroundTask(lease.release),
    )


def _download_range(raw: str | None, total: int) -> tuple[int, int]:
    if not raw:
        return 0, total - 1
    if not raw.lower().startswith("bytes=") or "," in raw:
        raise ValueError("仅支持单个字节范围")
    spec = raw.split("=", 1)[1].strip()
    if "-" not in spec:
        raise ValueError("无效的字节范围")
    start_text, end_text = (part.strip() for part in spec.split("-", 1))
    if not start_text:
        if not end_text.isdigit() or int(end_text) <= 0:
            raise ValueError("无效的字节范围")
        count = min(int(end_text), total)
        return total - count, total - 1
    if not start_text.isdigit() or (end_text and not end_text.isdigit()):
        raise ValueError("无效的字节范围")
    start = int(start_text)
    end = int(end_text) if end_text else total - 1
    if start >= total or end < start:
        raise ValueError("字节范围超出文件大小")
    return start, min(end, total - 1, start + MAX_DOWNLOAD_BYTES - 1)


@app.get("/")
async def index():
    index_file = STATIC_DIR / "index.html"
    if not await anyio.to_thread.run_sync(index_file.is_file):
        raise HTTPException(500, "前端未找到")
    return FileResponse(index_file)


if STATIC_DIR.is_dir():
    app.mount("/static", StaticFiles(directory=str(STATIC_DIR)), name="static")
