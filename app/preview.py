"""In-page video preview: reverse-proxy the CDN so the browser can play it."""

from __future__ import annotations

import asyncio
import codecs
from contextlib import suppress
from http.cookiejar import CookieJar, DefaultCookiePolicy
import json
import logging
from pathlib import Path
import re
import stat
import threading
import time
from urllib.parse import urlsplit

import anyio
import httpx
from fastapi import APIRouter, HTTPException, Query, Request
from fastapi.responses import JSONResponse, Response, StreamingResponse
from starlette.background import BackgroundTask

from .config import DOWNLOAD_TIMEOUT, MAX_PREVIEW_BYTES, MAX_PREVIEW_STREAMS, PREVIEW_TIMEOUT
from .cookies import CookieOpts, httpx_cookie_jar
from .download import _dl_headers
from .jobs import STORE
from .media_content import media_kind
from .network import BlockedUrlError, ensure_allowed_url_static, policy_async_client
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
        finally:
            with anyio.CancelScope(shield=True):
                await resp.aclose()
    raise httpx.TooManyRedirects(f"Exceeded {_MAX_REDIRECTS} redirects")


class _PreviewTransfer:
    """One preview owns its upstream response stream and admission lease until closed."""

    def __init__(self, lease) -> None:
        self.lease = lease
        self.response: httpx.Response | None = None
        self.closed = False
        _ACTIVE_PREVIEWS.add(self)

    async def attach_response(self, response: httpx.Response) -> None:
        if self.closed:
            with anyio.CancelScope(shield=True):
                await response.aclose()
            raise httpx.RequestError("Preview transfer closed during upstream open")
        self.response = response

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


_PREVIEW_MEDIA_KINDS = {"mp4", "webm", "flv", "ogg"}
_PREVIEW_MAGIC_BYTES = 16
_PREVIEW_SNIFF_BYTES = 4096
_HEAD_DRAIN_MAX_BYTES = 4096
_BINARY_CONTROL_RE = re.compile(rb"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]")
_HTML_XML_PREFIX_RE = re.compile(
    r"^(?:<!doctype\b|<\?xml\b|<!--|<!\[cdata\[|</?[a-z][a-z0-9:._-]*(?:[\s/>]))",
    re.IGNORECASE,
)
_JSON_OBJECT_PREFIX_RE = re.compile(r'^\{\s*(?:\}|"(?:[^"\\]|\\.)*"\s*:)')
_JSON_TRUNCATED_OBJECT_KEY_RE = re.compile(r'^\{\s*"(?:[^"\\]|\\.)+$')
_JSON_ARRAY_PREFIX_RE = re.compile(
    r'^\[\s*(?:'
    r'\]'
    r'|\{\s*(?:\}|")'
    r'|\[\s*(?:\]|\{|\[|"|-?\d|true\b|false\b|null\b)'
    r'|"(?:[^"\\]|\\.)*"(?:\s*[,\]])'
    r'|(?:-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?|true|false|null)(?:\s*[,\]])'
    r')'
)
_JSON_TRUNCATED_ARRAY_STRING_RE = re.compile(r'^\[\s*"(?:[^"\\]|\\.)+$')


async def _drain_small_response(resp: httpx.Response, started: float) -> None:
    """Best-effort drain of a small known-length body so HTTPX can return the socket to its pool."""
    chunks = resp.aiter_bytes()
    drained = 0
    try:
        while True:
            timeout = PREVIEW_TIMEOUT - (time.monotonic() - started)
            if timeout <= 0:
                break
            chunk = await asyncio.wait_for(anext(chunks, b""), timeout=timeout)
            if not chunk:
                break
            drained += len(chunk)
            if drained > _HEAD_DRAIN_MAX_BYTES:
                break
    except (TimeoutError, httpx.HTTPError):
        pass
    finally:
        with suppress(TimeoutError, httpx.HTTPError):
            await chunks.aclose()


def _is_rejected_content_type(content_type: str) -> bool:
    mime = content_type.split(";", 1)[0].strip().lower()
    return "html" in mime or "json" in mime or mime.startswith(("text/", "audio/"))


def _decode_utf8_prefix(prefix: bytes) -> str | None:
    """Decode UTF-8 strictly while tolerating a truncated trailing code point."""
    decoder = codecs.getincrementaldecoder("utf-8")(errors="strict")
    try:
        return decoder.decode(prefix, final=False)
    except UnicodeDecodeError:
        return None


def _looks_like_text_error_payload(prefix: bytes) -> bool:
    if _BINARY_CONTROL_RE.search(prefix):
        return False
    text = _decode_utf8_prefix(prefix)
    if text is None:
        return False
    stripped = text.lstrip("\ufeff \t\r\n")
    if not stripped:
        return False
    if stripped.startswith("<"):
        return _HTML_XML_PREFIX_RE.match(stripped) is not None
    if stripped.startswith("{"):
        if _JSON_OBJECT_PREFIX_RE.match(stripped) is not None:
            return True
        if len(stripped) >= _PREVIEW_MAGIC_BYTES and _JSON_TRUNCATED_OBJECT_KEY_RE.match(stripped) is not None:
            return True
        with suppress(json.JSONDecodeError):
            return isinstance(json.loads(stripped), dict)
        return False
    if stripped.startswith("["):
        if _JSON_ARRAY_PREFIX_RE.match(stripped) is not None:
            return True
        if len(stripped) >= _PREVIEW_MAGIC_BYTES and _JSON_TRUNCATED_ARRAY_STRING_RE.match(stripped) is not None:
            return True
        with suppress(json.JSONDecodeError):
            return isinstance(json.loads(stripped), list)
        return False
    return False


def _needs_more_midstream_sniff(prefix: bytes) -> bool:
    if len(prefix) < _PREVIEW_MAGIC_BYTES:
        return True
    trimmed = prefix.removeprefix(b"\xef\xbb\xbf").lstrip(b" \t\r\n")
    if not trimmed:
        return True
    return len(trimmed) < _PREVIEW_MAGIC_BYTES and _BINARY_CONTROL_RE.search(trimmed) is None


def _is_valid_preview_prefix(prefix: bytes, content_type: str, *, starts_at_zero: bool) -> bool:
    if not prefix:
        return False
    kind = media_kind(prefix, content_type)
    if kind in _PREVIEW_MEDIA_KINDS:
        return True
    if starts_at_zero:
        # A client can request only the first eight bytes of a complete MP4 file.
        return len(prefix) == 8 and prefix[4:] == b"ftyp" and int.from_bytes(prefix[:4], "big") >= 12
    return kind is None and not _looks_like_text_error_payload(prefix)


class ManagedStreamingResponse(StreamingResponse):
    async def __call__(self, scope, receive, send) -> None:
        try:
            await super().__call__(scope, receive, send)
        finally:
            # A send failure can leave the iterator suspended at its last yield.
            with anyio.CancelScope(shield=True):
                try:
                    close = getattr(self.body_iterator, "aclose", None)
                    if close is not None:
                        await close()
                finally:
                    if self.background is not None:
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


async def _store_get(job_id: str):
    if hasattr(STORE, "get_with_expired") and "get" not in STORE.__dict__:
        item, expired = STORE.get_with_expired(job_id)
        if expired is not None:
            await anyio.to_thread.run_sync(STORE.cleanup_jobs, [expired])
        return item
    return await anyio.to_thread.run_sync(STORE.get, job_id)


@router.api_route("/api/preview", methods=["GET", "HEAD"])
async def preview(request: Request, job: str = Query(..., min_length=8, max_length=64)):
    principal = request.client.host if request.client else "local"
    if not PREVIEW_RATE.allow(principal):
        raise HTTPException(429, "请求过于频繁，请稍后重试")
    item = await _store_get(job)
    if item is None:
        raise HTTPException(404, "任务不存在或已过期，请重新解析")
    lease = PREVIEW_ADMISSION.try_acquire()
    if lease is None:
        raise HTTPException(429, "预览连接过多，请稍后重试")

    # Serve already-downloaded local file directly (supports Range/seeking even for merged DASH/HLS).
    total: int | None = None
    try:
        if item.filepath:
            local_path = Path(item.filepath)
            total = await anyio.to_thread.run_sync(_probe_local_file, local_path)
            if total is not None:
                return _local_response(local_path, total, request, item.ext, lease)
    except ValueError as exc:
        lease.release()
        err_headers = {"Content-Range": f"bytes */{total}"} if total is not None else None
        raise HTTPException(416, str(exc), headers=err_headers) from exc
    except BaseException:
        lease.release()
        raise

    transfer = _PreviewTransfer(lease)
    handed_off = False
    try:
        extra = item.extra or {}
        if extra.get("preview_available") is False:
            return JSONResponse(_UNSUPPORTED, status_code=415)
        target_url = extra.get("preview_direct_url") or (None if item.needs_merge else item.direct_url)
        if not isinstance(target_url, str) or is_hls(target_url):
            return JSONResponse(_UNSUPPORTED, status_code=415)
        try:
            parsed = urlsplit(target_url)
            if parsed.scheme not in {"http", "https"} or not parsed.hostname or parsed.path.lower().endswith(".mpd"):
                return JSONResponse(_UNSUPPORTED, status_code=415)
            ensure_allowed_url_static(target_url)
        except ValueError as exc:
            raise HTTPException(403, str(exc)) from exc

        extra_headers = extra.get("http_headers") if target_url == item.direct_url else extra.get("preview_http_headers")
        headers = _dl_headers(target_url, item.page_url, extra_headers=extra_headers)
        headers["Accept-Encoding"] = "identity"
        rng = request.headers.get("range")
        client_end: int | None = None
        if request.method == "HEAD" and not rng:
            # Avoid initiating a full upstream body transfer for HEAD metadata probes.
            headers["Range"] = "bytes=0-0"
        else:
            try:
                bounded = _bounded_range(rng)
            except ValueError as exc:
                raise HTTPException(416, str(exc)) from exc
            if request.method == "GET":
                headers["Range"], client_end = _widen_start_probe_range(bounded)
            else:
                headers["Range"] = bounded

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
            response = await asyncio.wait_for(
                _open_upstream(client, str(target_url), headers, cookies),
                timeout=PREVIEW_TIMEOUT,
            )
            await transfer.attach_response(response)
        except BlockedUrlError as exc:
            raise HTTPException(403, str(exc)) from exc
        except Exception as exc:
            log.warning("preview upstream open failed job=%s error_type=%s", job, type(exc).__name__)
            raise HTTPException(502, "预览失败") from exc
        resp = transfer.response

        if resp.status_code == 416:
            content_range = resp.headers.get("content-range", "")
            if request.method == "HEAD" and not rng and content_range.strip().lower() == "bytes */0":
                return Response(
                    media_type=_media_type(resp.headers.get("content-type"), item.ext),
                    headers={"Content-Length": "0", "Accept-Ranges": "bytes", "Cache-Control": "no-store"},
                )
            err_headers = {}
            if resp.headers.get("content-range"):
                err_headers["Content-Range"] = resp.headers["content-range"]
            raise HTTPException(416, "字节范围超出文件大小", headers=err_headers or None)

        if resp.status_code not in {200, 206}:
            log.warning("preview upstream status=%s job=%s", resp.status_code, job)
            raise HTTPException(502, "预览失败")

        upstream_ct = resp.headers.get("content-type") or ""
        if _is_rejected_content_type(upstream_ct):
            log.warning("preview upstream non-media content-type=%s job=%s", upstream_ct[:48], job)
            raise HTTPException(502, "预览失败：上游未返回有效的视频内容")

        if resp.headers.get("content-encoding", "identity").lower() != "identity":
            raise HTTPException(502, "预览服务器未返回原始媒体字节")
        declared = resp.headers.get("content-length")
        try:
            if declared is not None and (not declared.isascii() or not declared.isdigit()):
                raise ValueError
            declared_size = int(declared) if declared is not None else None
        except ValueError as exc:
            raise HTTPException(502, "预览服务器返回了无效的内容长度") from exc

        status = resp.status_code
        media = _media_type(upstream_ct, item.ext)
        raw_content_range = resp.headers.get("content-range")
        content_range = _parse_content_range(raw_content_range) if status == 206 else None
        out = {
            "Accept-Ranges": resp.headers.get("accept-ranges") or "bytes",
            "Content-Disposition": "inline",
            "Cache-Control": "no-store",
            "X-Content-Type-Options": "nosniff",
        }
        if status == 206 and raw_content_range:
            out["Content-Range"] = raw_content_range
        if declared_size is not None:
            out["Content-Length"] = str(declared_size)

        if status == 206 and (request.method != "HEAD" or rng):
            if content_range is None or not _matches_requested_range(headers["Range"], content_range):
                raise HTTPException(502, "预览服务器返回了无效的字节范围")
            range_size = content_range[1] - content_range[0] + 1
            if declared_size is not None and declared_size != range_size:
                raise HTTPException(502, "预览字节范围与内容长度不一致")
            declared_size = range_size
            out["Content-Length"] = str(range_size)

        if request.method == "HEAD":
            if declared_size is not None and declared_size <= _HEAD_DRAIN_MAX_BYTES:
                await _drain_small_response(resp, started)
            # If we probed with Range: bytes=0-0, derive full Content-Length from Content-Range.
            if not rng and resp.status_code == 206:
                if content_range is not None and content_range[2] is not None:
                    out["Content-Length"] = str(content_range[2])
                else:
                    out.pop("Content-Length", None)
                out.pop("Content-Range", None)
                status = 200
            response = Response(status_code=status, media_type=media, headers=out)
            if "Content-Length" not in out and "content-length" in response.headers:
                del response.headers["content-length"]
            return response

        if content_range is not None and not rng:
            start, end, total_size = content_range
            if start == 0 and total_size is not None and end == total_size - 1:
                status = 200
                out.pop("Content-Range", None)
        if declared_size is not None and declared_size > MAX_PREVIEW_BYTES:
            raise HTTPException(502, "预览响应超过单次传输上限")

        budget = MAX_PREVIEW_BYTES if declared_size is None else declared_size
        if status == 206 and client_end is not None and content_range is not None:
            received_start, received_end, total_size = content_range
            slice_end = min(received_end, client_end)
            total_text = "*" if total_size is None else str(total_size)
            out["Content-Range"] = f"bytes {received_start}-{slice_end}/{total_text}"
            budget = slice_end - received_start + 1
            out["Content-Length"] = str(budget)

        chunks = resp.aiter_bytes()
        starts_at_zero = content_range is None or content_range[0] == 0
        first = b""
        try:
            while len(first) < _PREVIEW_SNIFF_BYTES:
                timeout = PREVIEW_TIMEOUT - (time.monotonic() - started)
                chunk = await asyncio.wait_for(anext(chunks, b""), timeout=max(0, timeout))
                if not chunk:
                    break
                first += chunk
                sniff_window = first[:_PREVIEW_SNIFF_BYTES]
                if not starts_at_zero and _needs_more_midstream_sniff(sniff_window):
                    continue
                if _is_valid_preview_prefix(sniff_window, upstream_ct, starts_at_zero=starts_at_zero):
                    break
        except (TimeoutError, httpx.HTTPError) as exc:
            raise HTTPException(502, "预览读取失败或超时") from exc
        if not _is_valid_preview_prefix(first[:_PREVIEW_SNIFF_BYTES], upstream_ct, starts_at_zero=starts_at_zero):
            await chunks.aclose()
            raise HTTPException(502, "预览失败：上游未返回有效的视频内容")

        async def body():
            remaining = budget
            try:
                data = first[:remaining]
                remaining -= len(data)
                if data:
                    yield data
                while remaining > 0:
                    timeout = PREVIEW_TIMEOUT - (time.monotonic() - started)
                    if timeout <= 0:
                        break
                    chunk = await asyncio.wait_for(anext(chunks, b""), timeout=timeout)
                    if not chunk:
                        break
                    data = chunk[:remaining]
                    remaining -= len(data)
                    yield data
                # Advance past any remaining upstream chunks to complete HTTPX's response stream.
                # Closing a half-consumed iterator forfeits the reusable connection.
                if remaining == 0 and declared_size is not None:
                    with suppress(TimeoutError, httpx.HTTPError):
                        while True:
                            timeout = PREVIEW_TIMEOUT - (time.monotonic() - started)
                            if timeout <= 0:
                                break
                            if not await asyncio.wait_for(anext(chunks, b""), timeout=timeout):
                                break
            finally:
                try:
                    await chunks.aclose()
                finally:
                    await transfer.close()

        response = ManagedStreamingResponse(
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


def _widen_start_probe_range(bounded: str) -> tuple[str, int | None]:
    """Expand short bytes=0-N GET probes to 16 bytes so container magic can be verified."""
    spec = bounded.removeprefix("bytes=")
    start_text, end_text = spec.split("-", 1)
    if start_text != "0" or not end_text.isdigit():
        return bounded, None
    client_end = int(end_text)
    probe_end = min(_PREVIEW_MAGIC_BYTES - 1, MAX_PREVIEW_BYTES - 1)
    if client_end >= probe_end:
        return bounded, None
    return f"bytes=0-{probe_end}", client_end


def _parse_content_range(raw: str | None) -> tuple[int, int, int | None] | None:
    """Parse 'bytes <start>-<end>/<total>' into (start, end, total), or None if invalid."""
    if not raw or not raw.isascii():
        return None
    text = raw.strip()
    if not text.lower().startswith("bytes "):
        return None
    spec = text[6:].strip()
    if "/" not in spec:
        return None
    range_part, total_part = (part.strip() for part in spec.split("/", 1))
    if "-" not in range_part or (total_part != "*" and not total_part.isdigit()):
        return None
    start_part, end_part = (part.strip() for part in range_part.split("-", 1))
    if not start_part.isdigit() or not end_part.isdigit():
        return None
    try:
        start, end = int(start_part), int(end_part)
        total = None if total_part == "*" else int(total_part)
    except ValueError:
        return None
    if start > end or (total is not None and end >= total):
        return None
    return start, end, total


def _matches_requested_range(requested: str, received: tuple[int, int, int | None]) -> bool:
    start, end, total = received
    first, last = requested.removeprefix("bytes=").split("-", 1)
    if first:
        return start == int(first) and end <= int(last)
    count = int(last)
    if total is None:
        return end - start + 1 <= count
    return start == max(0, total - count) and end == total - 1


def _probe_local_file(path: Path) -> int | None:
    try:
        st = path.stat()
    except OSError:
        return None
    if not stat.S_ISREG(st.st_mode) or st.st_size <= 0:
        return None
    return st.st_size


async def stream_local_file(
    path: Path,
    start: int,
    length: int,
    timeout: float,
    lease,
    chunk_size: int = 64 * 1024,
):
    deadline = time.monotonic() + timeout
    remaining = length
    holder: list = []
    closed = False
    lock = threading.Lock()

    def _open_and_seek():
        fh = path.open("rb")
        try:
            fh.seek(start)
        except BaseException:
            fh.close()
            raise
        with lock:
            if closed:
                fh.close()
                return None
            holder.append(fh)
        return fh

    def _read_chunk(size: int) -> bytes:
        with lock:
            if closed or not holder:
                return b""
            return holder[0].read(size)

    def _close_handle() -> None:
        nonlocal closed
        with lock:
            closed = True
            fh_to_close = holder.pop() if holder else None
            if fh_to_close is not None:
                fh_to_close.close()

    try:
        fh = await anyio.to_thread.run_sync(_open_and_seek)
        if fh is None:
            return
        while remaining > 0 and time.monotonic() < deadline:
            chunk = await anyio.to_thread.run_sync(_read_chunk, min(chunk_size, remaining))
            if not chunk:
                break
            remaining -= len(chunk)
            yield chunk
    finally:
        try:
            with anyio.CancelScope(shield=True):
                await anyio.to_thread.run_sync(_close_handle)
        finally:
            lease.release()


def _local_response(path: Path, total: int, request: Request, ext: str | None, lease):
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

    return ManagedStreamingResponse(
        stream_local_file(path, start, length, PREVIEW_TIMEOUT, lease),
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
