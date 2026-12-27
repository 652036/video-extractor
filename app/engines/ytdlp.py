"""yt-dlp engine (required). Prefer watermark-free formats for TikTok/Douyin."""

from __future__ import annotations

from contextlib import redirect_stdout
import io
import json
import os
from pathlib import Path
import math
import subprocess
import sys
import threading
import time
from typing import Any
from urllib.parse import urlparse

import httpcore
import httpx
import yt_dlp
from yt_dlp.networking.common import Request, RequestHandler, Response
from yt_dlp.networking.exceptions import HTTPError, RequestError, TransportError

from ..config import UA
from ..cookies import CookieOpts, cookie_scope, current, ytdlp_cookie_opts
from ..egress_proxy import get_egress_proxy, proxy_subprocess_env
from ..network import BlockedUrlError, ensure_allowed_url, ensure_allowed_url_static, policy_client
from ..redaction import redact_text
from ..util import is_hls, looks_like_login_error, platform_of

# Explicit yt-dlp extractor allowlist matching supported public platforms in app/util.py.
# Excludes 'generic' and 'default' fallback extractors.
ALLOWED_EXTRACTORS: tuple[str, ...] = (
    "Douyin",
    "TikTok",
    "BiliBili",
    "XiaoHongShu",
    "Weibo",
    "WeiboVideo",
    "youtube",
    "Instagram",
    "twitter",
    "twitter:card",
    "twitter:amplify",
    "twitter:broadcast",
    "facebook",
    "facebook:reel",
    "FacebookPluginsVideo",
    "Reddit",
    "vimeo",
)

# ffmpeg's http/https protocols internally require the tcp/tls sub-protocols to open
# connections (including through HTTP_PROXY), while excluding file/pipe/concat/data.
# Normal HLS downloads stay inside yt-dlp's native HLS downloader (_PolicyHttpxRH)
# because hls_prefer_native=True is set in _ydl_opts; any ffmpeg fallback runs in an
# isolated download subprocess with proxy_subprocess_env enforcing ValidatingEgressProxy.
_FFMPEG_PROTOCOL_WHITELIST = "http,https,tcp,tls,crypto"
_MAX_ERROR_BODY_BYTES = 64 * 1024
_REAL_YOUTUBEDL = yt_dlp.YoutubeDL
_REAL_YDL_EXTRACT_INFO = yt_dlp.YoutubeDL.extract_info


class _HttpxByteStream(io.RawIOBase):
    """Readable byte stream backed by a streaming httpx.Response."""

    def __init__(self, response: httpx.Response) -> None:
        self._response = response
        self._iter = response.iter_bytes()
        self._buf = bytearray()
        self._eof = False

    def readable(self) -> bool:
        return True

    def readinto(self, b: bytearray | memoryview) -> int:
        if self.closed:
            raise ValueError("I/O operation on closed stream")
        target_len = len(b)
        if target_len == 0:
            return 0
        while not self._buf and not self._eof:
            try:
                chunk = next(self._iter)
            except StopIteration:
                self._eof = True
                break
            except (httpx.HTTPError, httpcore.NetworkError) as exc:
                raise TransportError(cause=exc) from exc
            if chunk:
                self._buf.extend(chunk)
        if not self._buf:
            return 0
        n = min(target_len, len(self._buf))
        b[:n] = self._buf[:n]
        del self._buf[:n]
        return n

    def close(self) -> None:
        if self.closed:
            return
        try:
            self._response.close()
        finally:
            super().close()


class _PolicyHttpxResponse(Response):
    """yt-dlp Response adapter backed by an httpx streaming response or buffered error body."""

    def __init__(
        self,
        response: httpx.Response,
        *,
        buffered_body: bytes | None = None,
    ) -> None:
        if buffered_body is not None:
            fp: io.IOBase = io.BytesIO(buffered_body)
        else:
            raw_stream = _HttpxByteStream(response)
            fp = io.BufferedReader(raw_stream)
        encoding = (response.headers.get("content-encoding") or "").strip().lower()
        decoded = bool(encoding and encoding != "identity")
        super().__init__(
            fp=fp,
            url=str(response.url),
            headers={},
            status=response.status_code,
            reason=response.reason_phrase,
        )
        for name, value in response.headers.multi_items():
            low = name.lower()
            if decoded and low in {"content-encoding", "content-length"}:
                continue
            self.headers.add_header(name, value)

    @classmethod
    def from_buffered(cls, response: httpx.Response, body: bytes) -> _PolicyHttpxResponse:
        return cls(response, buffered_body=body)


class _PolicyHttpxRH(RequestHandler):
    """yt-dlp RequestHandler enforcing app/network.py URL validation and connect-time IP pinning."""

    RH_NAME = "PolicyHttpx"
    _SUPPORTED_URL_SCHEMES = ("http", "https")
    _SUPPORTED_PROXY_SCHEMES = ("http", "https")

    def __init__(self, *args: Any, **kwargs: Any) -> None:
        super().__init__(*args, **kwargs)
        self._client_lock = threading.Lock()
        self._clients: dict[int | None, tuple[httpx.Client, Any]] = {}

    def _check_extensions(self, extensions: dict[str, Any]) -> None:
        super()._check_extensions(extensions)
        extensions.pop("cookiejar", None)
        extensions.pop("timeout", None)
        extensions.pop("legacy_ssl", None)
        extensions.pop("keep_header_casing", None)

    def _get_client(self, cookiejar: Any) -> httpx.Client:
        key = id(cookiejar) if cookiejar is not None else None
        with self._client_lock:
            entry = self._clients.get(key)
            if entry is not None:
                return entry[0]

            cookies = httpx.Cookies(cookiejar) if cookiejar is not None else None
            extra_hooks: dict[str, list[Any]] = {}
            if cookies is not None:
                def apply_cookie_scope(httpx_req: httpx.Request) -> None:
                    httpx_req.headers.pop("Cookie", None)
                    cookies.set_cookie_header(httpx_req)

                extra_hooks["request"] = [apply_cookie_scope]

            client = policy_client(
                follow_redirects=True,
                max_redirects=20,
                timeout=self.timeout,
                verify=self.verify,
                trust_env=False,
                cookies=cookies.jar if cookies is not None else None,
                event_hooks=extra_hooks or None,
            )
            self._clients[key] = (client, cookiejar)
            return client

    def close(self) -> None:
        with self._client_lock:
            entries = list(self._clients.values())
            self._clients.clear()
        for client, _ in entries:
            try:
                client.close()
            except Exception:
                pass
        super().close()

    def _send(self, request: Request) -> Response:
        try:
            ensure_allowed_url_static(request.url)
        except BlockedUrlError as exc:
            raise RequestError(f"Blocked by network policy: {exc}", cause=exc) from exc

        headers = dict(self._get_headers(request))
        cookiejar = self._get_cookiejar(request)
        timeout = self._calculate_timeout(request)
        client = self._get_client(cookiejar)

        content: Any = request.data
        if isinstance(content, io.IOBase):
            content = content.read()

        try:
            httpx_req = client.build_request(
                method=request.method,
                url=request.url,
                headers=headers,
                content=content,
                timeout=timeout,
            )
            httpx_resp = client.send(httpx_req, stream=True)
        except BlockedUrlError as exc:
            raise RequestError(f"Blocked by network policy: {exc}", cause=exc) from exc
        except (httpx.TimeoutException, httpx.NetworkError, httpcore.NetworkError) as exc:
            raise TransportError(cause=exc) from exc
        except httpx.HTTPError as exc:
            raise RequestError(cause=exc) from exc

        if httpx_resp.status_code >= 400:
            body_chunks: list[bytes] = []
            remaining = _MAX_ERROR_BODY_BYTES
            try:
                for chunk in httpx_resp.iter_bytes():
                    if not chunk:
                        continue
                    if len(chunk) >= remaining:
                        body_chunks.append(chunk[:remaining])
                        break
                    body_chunks.append(chunk)
                    remaining -= len(chunk)
            except (httpx.HTTPError, httpcore.NetworkError):
                pass
            finally:
                httpx_resp.close()
            error_adapter = _PolicyHttpxResponse.from_buffered(httpx_resp, b"".join(body_chunks))
            raise HTTPError(error_adapter)

        try:
            return _PolicyHttpxResponse(httpx_resp)
        except Exception:
            httpx_resp.close()
            raise


def _install_policy_request_handler(ydl: Any) -> None:
    """Restrict a YoutubeDL instance to use only _PolicyHttpxRH (fail closed)."""
    builder = getattr(ydl, "build_request_director", None)
    if not callable(builder):
        raise RuntimeError(
            "yt-dlp YoutubeDL instance is missing build_request_director; cannot enforce request policy"
        )
    director = builder([_PolicyHttpxRH], [])
    handlers = getattr(director, "handlers", None)
    if handlers is not None and list(handlers.keys()) != [_PolicyHttpxRH.RH_KEY]:
        raise RuntimeError(
            "yt-dlp request director did not install _PolicyHttpxRH as sole handler"
        )
    ydl._request_director = director


def _format_for(url: str) -> str:
    host = (urlparse(url).hostname or "").lower()
    if "tiktok.com" in host or "douyin.com" in host or "iesdouyin.com" in host:
        # 'download' is the classic no-watermark TikTok format id
        return "download/best[format_note!*=watermark]/bv*+ba/b"
    return "bv*[ext=mp4]+ba[ext=m4a]/bv*+ba/best"


def _audio_format_for(target_format: str = "original") -> str:
    fmt = (target_format or "original").strip().lower()
    if fmt == "m4a":
        return "ba[ext=m4a]/ba[acodec^=mp4a]/ba/bestaudio/best"
    return "ba[ext=m4a]/ba[acodec^=mp4a]/ba/bestaudio/best"


def _ydl_opts(
    url: str,
    *,
    download: bool = False,
    outtmpl: str | None = None,
    proxy_url: str | None = None,
    audio_only: bool = False,
    audio_format: str = "original",
) -> dict:
    opts: dict = {
        "quiet": True,
        "no_warnings": True,
        "noprogress": True,
        "noplaylist": True,
        "skip_download": not download,
        "format": _audio_format_for(audio_format) if audio_only else _format_for(url),
        "socket_timeout": 15,
        "retries": 2,
        "http_headers": {"User-Agent": UA},
        "cachedir": False,
        "allowed_extractors": list(ALLOWED_EXTRACTORS),
        "enable_file_urls": False,
        "hls_prefer_native": True,
        "external_downloader_args": {
            "ffmpeg_i": ["-protocol_whitelist", _FFMPEG_PROTOCOL_WHITELIST],
        },
        "extractor_args": {"twitter": {"api": ["syndication", "legacy"]}},
    }
    if not audio_only:
        opts["merge_output_format"] = "mp4"
    if proxy_url:
        opts["proxy"] = proxy_url
    cookie_opts = ytdlp_cookie_opts(current())
    opts.update(cookie_opts)
    # Logged-in / cookie path: Vimeo anonymous macos OAuth is dead; web client needs cookies.
    if cookie_opts:
        args = dict(opts.get("extractor_args") or {})
        args.setdefault("vimeo", {})
        args["vimeo"] = dict(args.get("vimeo") or {})
        args["vimeo"].setdefault("client", ["web"])
        opts["extractor_args"] = args
    if outtmpl:
        opts["outtmpl"] = outtmpl
        opts["restrictfilenames"] = False
    return opts


class YtDlpEngine:
    stage = 20
    name = "yt-dlp"

    def available(self) -> bool:
        return True

    def version(self) -> str:
        return getattr(yt_dlp.version, "__version__", "unknown")

    def extract(self, url: str) -> dict:
        try:
            ensure_allowed_url(url)
            with yt_dlp.YoutubeDL(_ydl_opts(url)) as ydl:
                _install_policy_request_handler(ydl)
                info = ydl.extract_info(url, download=False)
        except BlockedUrlError as exc:
            return {"ok": False, "error": _short_err(str(exc))}
        except yt_dlp.utils.DownloadError as exc:
            msg = str(exc)
            if looks_like_login_error(msg):
                return {"ok": False, "error": _short_err(msg), "needs_cookie": True}
            return {"ok": False, "error": _short_err(msg)}
        except Exception as exc:
            msg = str(exc)
            if looks_like_login_error(msg):
                return {"ok": False, "error": _short_err(msg), "needs_cookie": True}
            return {"ok": False, "error": _short_err(msg)}

        if not info:
            return {"ok": False, "error": "yt-dlp 未返回信息"}
        if info.get("_type") == "playlist" and info.get("entries"):
            info = info["entries"][0] or {}

        requested = info.get("requested_downloads") or []
        fmt = requested[0] if requested else info
        req_formats = fmt.get("requested_formats") or info.get("requested_formats") or []
        direct = fmt.get("url") or info.get("url")
        ext = (fmt.get("ext") or info.get("ext") or "mp4").lstrip(".")
        filesize = fmt.get("filesize") or fmt.get("filesize_approx") or info.get("filesize") or info.get("filesize_approx")
        if not filesize and req_formats:
            sizes = [f.get("filesize") or f.get("filesize_approx") for f in req_formats if isinstance(f, dict)]
            if sizes and all(sizes):
                filesize = sum(int(s) for s in sizes)
        formats = info.get("formats") or []
        vcodec = fmt.get("vcodec") or info.get("vcodec")
        has_audio_in_formats = _formats_have_audio(formats)
        video_only_with_audio_available = (
            not _is_none_codec(vcodec)
            and ((_format_has_no_audio(fmt, info) and has_audio_in_formats)
                 or (not _format_has_audio(fmt, info) and _formats_have_separate_audio(formats)))
        )
        audio_only = _is_none_codec(vcodec) or _format_is_audio_only(fmt, info)
        non_progressive = _is_non_progressive(direct, fmt, info)
        needs_merge = bool(
            (not direct)
            or len(req_formats) > 1
            or video_only_with_audio_available
            or audio_only
            or non_progressive
        )
        http_headers = _extract_headers(fmt, info, req_formats)
        preview_direct, preview_headers = _pick_preview_format(formats)
        if not needs_merge:
            if not preview_direct:
                preview_direct = direct
                preview_headers = http_headers
            elif preview_direct == direct and not preview_headers:
                preview_headers = http_headers
        ie = info.get("extractor_key") or info.get("ie_key") or info.get("extractor") or "yt-dlp"
        title = info.get("title") or info.get("fulltitle") or "video"
        thumb = info.get("thumbnail")
        if not thumb and info.get("thumbnails"):
            thumb = (info["thumbnails"][-1] or {}).get("url")
        if not direct and not info.get("formats"):
            return {"ok": False, "error": "未找到可下载的媒体"}
        return {
            "ok": True,
            "title": title,
            "ext": ext or "mp4",
            "filesize": int(filesize) if filesize else None,
            "thumbnail": thumb,
            "extractor": self.name,
            "extractor_key": ie,
            "platform": platform_of(url, ie),
            "direct_url": direct,
            "preview_direct_url": preview_direct,
            "http_headers": http_headers,
            "preview_http_headers": preview_headers,
            "needs_merge": needs_merge,
            "page_url": url,
        }

    def extract_audio(self, url: str, target_format: str = "original") -> dict:
        requested_fmt = (target_format or "original").strip().lower()
        try:
            ensure_allowed_url(url)
            with yt_dlp.YoutubeDL(
                _ydl_opts(url, audio_only=True, audio_format=requested_fmt)
            ) as ydl:
                _install_policy_request_handler(ydl)
                info = ydl.extract_info(url, download=False)
        except BlockedUrlError as exc:
            return {"ok": False, "error": _short_err(str(exc))}
        except yt_dlp.utils.DownloadError as exc:
            msg = str(exc)
            if looks_like_login_error(msg):
                return {"ok": False, "error": _short_err(msg), "needs_cookie": True}
            return {"ok": False, "error": _short_err(msg)}
        except Exception as exc:
            msg = str(exc)
            if looks_like_login_error(msg):
                return {"ok": False, "error": _short_err(msg), "needs_cookie": True}
            return {"ok": False, "error": _short_err(msg)}

        if not info:
            return {"ok": False, "error": "yt-dlp 未返回信息"}
        if info.get("_type") == "playlist" and info.get("entries"):
            info = info["entries"][0] or {}

        requested = info.get("requested_downloads") or []
        fmt = requested[0] if requested else info
        req_formats = fmt.get("requested_formats") or info.get("requested_formats") or []
        selected_from_requested_formats = False
        if not fmt.get("url") and req_formats:
            # Metadata-only entries cannot supply the direct audio URL. A video
            # or storyboard next to them must not override the selected audio.
            candidate = next(
                (
                    f
                    for f in req_formats
                    if isinstance(f, dict)
                    and isinstance(f.get("url"), str)
                    and f["url"].strip()
                    and _format_is_audio_only(f)
                    and _format_has_audio(f)
                ),
                None,
            )
            if candidate is not None:
                fmt = candidate
                selected_from_requested_formats = True
        direct = fmt.get("url") or info.get("url")
        if not direct and not info.get("formats"):
            return {"ok": False, "error": "未找到可提取的音频"}
        parent_info = None if selected_from_requested_formats else info
        vcodec = fmt.get("vcodec") or (parent_info or {}).get("vcodec")
        audio_only = _is_none_codec(vcodec) or _format_is_audio_only(fmt, parent_info)
        if _format_has_no_audio(fmt, parent_info):
            return {"ok": False, "error": "该视频未包含音频轨道"}
        source_ext = (fmt.get("ext") or info.get("ext") or "m4a").lstrip(".").lower()
        filesize = (
            fmt.get("filesize")
            or fmt.get("filesize_approx")
            or info.get("filesize")
            or info.get("filesize_approx")
        )
        needs_ffmpeg = (
            (not audio_only)
            or (requested_fmt == "mp3" and source_ext != "mp3")
            or (requested_fmt == "m4a" and source_ext != "m4a")
        )
        out_ext = (
            "mp3"
            if requested_fmt == "mp3"
            else ("m4a" if requested_fmt == "m4a" or not audio_only else source_ext)
        )
        non_progressive = _is_non_progressive(direct, fmt, info)
        preview_available = bool(direct and audio_only and not non_progressive)
        http_headers = _extract_headers(
            fmt, info, [] if selected_from_requested_formats else req_formats
        )
        ie = info.get("extractor_key") or info.get("ie_key") or info.get("extractor") or "yt-dlp"
        title = info.get("title") or info.get("fulltitle") or "audio"
        thumb = info.get("thumbnail")
        if not thumb and info.get("thumbnails"):
            thumb = (info["thumbnails"][-1] or {}).get("url")
        return {
            "ok": True,
            "media_type": "audio",
            "title": title,
            "ext": out_ext or "m4a",
            "source_ext": source_ext or "m4a",
            "filesize": int(filesize) if filesize else None,
            "thumbnail": thumb,
            "extractor": self.name,
            "extractor_key": ie,
            "platform": platform_of(url, ie),
            "direct_url": direct,
            "http_headers": http_headers,
            "audio_only": audio_only,
            "needs_ffmpeg": needs_ffmpeg,
            "preview_available": preview_available,
            "requested_format": requested_fmt,
            "page_url": url,
            "_url_policy_checked": True,
        }

    def download_audio_to(
        self,
        url: str,
        outtmpl: str,
        *,
        target_format: str = "original",
        max_bytes: int,
        max_seconds: float,
    ) -> str | None:
        return self.download_to(
            url,
            outtmpl,
            max_bytes=max_bytes,
            max_seconds=max_seconds,
            audio_only=True,
            audio_format=target_format,
        )

    def download_to(
        self,
        url: str,
        outtmpl: str,
        *,
        max_bytes: int,
        max_seconds: float,
        audio_only: bool = False,
        audio_format: str = "original",
    ) -> str | None:
        ensure_allowed_url(url)
        proxy = get_egress_proxy()
        try:
            if (
                yt_dlp.YoutubeDL is not _REAL_YOUTUBEDL
                or yt_dlp.YoutubeDL.extract_info is not _REAL_YDL_EXTRACT_INFO
            ):
                return _download_in_process(
                    url,
                    outtmpl,
                    max_bytes=max_bytes,
                    max_seconds=max_seconds,
                    proxy_url=proxy.proxy_url,
                    audio_only=audio_only,
                    audio_format=audio_format,
                )
            return _download_in_subprocess(
                url,
                outtmpl,
                max_bytes=max_bytes,
                max_seconds=max_seconds,
                proxy_url=proxy.proxy_url,
                audio_only=audio_only,
                audio_format=audio_format,
            )
        except BaseException:
            _cleanup_download_artifacts(outtmpl)
            raise


def _download_in_process(
    url: str,
    outtmpl: str,
    *,
    max_bytes: int,
    max_seconds: float,
    proxy_url: str,
    audio_only: bool = False,
    audio_format: str = "original",
) -> str | None:
    opts = _ydl_opts(
        url,
        download=True,
        outtmpl=outtmpl,
        proxy_url=proxy_url,
        audio_only=audio_only,
        audio_format=audio_format,
    )
    opts["skip_download"] = False
    budget = _DownloadBudget(max_bytes=max_bytes, max_seconds=max_seconds)
    opts["max_filesize"] = max_bytes
    opts["progress_hooks"] = [budget.check]
    with yt_dlp.YoutubeDL(opts) as ydl:
        _install_policy_request_handler(ydl)
        info = ydl.extract_info(url, download=True)
        if not info:
            return None
        if info.get("_type") == "playlist" and info.get("entries"):
            info = info["entries"][0] or {}
        req = info.get("requested_downloads") or []
        path = (
            req[0].get("filepath") if req and isinstance(req[0], dict) else None
        ) or info.get("_filename")
        result = path or ydl.prepare_filename(info)
    if result and Path(result).is_file() and Path(result).stat().st_size > max_bytes:
        raise yt_dlp.utils.DownloadError("文件过大")
    return result


def _download_in_subprocess(
    url: str,
    outtmpl: str,
    *,
    max_bytes: int,
    max_seconds: float,
    proxy_url: str,
    audio_only: bool = False,
    audio_format: str = "original",
) -> str | None:
    """Run yt-dlp download in an isolated subprocess with proxy_subprocess_env."""
    cookie_opts = current()
    payload = {
        "url": url,
        "outtmpl": outtmpl,
        "max_bytes": max_bytes,
        "max_seconds": max_seconds,
        "proxy_url": proxy_url,
        "cookiefile": cookie_opts.cookiefile,
        "cookies_from_browser": cookie_opts.cookies_from_browser,
        "audio_only": audio_only,
        "audio_format": audio_format,
    }
    child_env = proxy_subprocess_env(proxy_url)
    repo_root = str(Path(__file__).resolve().parents[2])
    existing_pypath = child_env.get("PYTHONPATH")
    child_env["PYTHONPATH"] = f"{repo_root}{os.pathsep}{existing_pypath}" if existing_pypath else repo_root
    try:
        proc = subprocess.run(
            [sys.executable, "-m", "app.engines.ytdlp"],
            input=json.dumps(payload),
            capture_output=True,
            text=True,
            timeout=max(1.0, float(max_seconds) + 15.0),
            env=child_env,
            check=False,
        )
    except subprocess.TimeoutExpired as exc:
        raise yt_dlp.utils.DownloadError("下载超时") from exc

    raw_out = (proc.stdout or "").strip()
    if not raw_out:
        err_msg = _short_err(proc.stderr or f"yt-dlp 子进程失败 (exit={proc.returncode})")
        raise yt_dlp.utils.DownloadError(err_msg)
    try:
        data = json.loads(raw_out.splitlines()[-1])
    except json.JSONDecodeError as exc:
        raise yt_dlp.utils.DownloadError(_short_err(proc.stderr or raw_out)) from exc

    if data.get("ok"):
        return data.get("result")
    err_type = data.get("error_type") or "DownloadError"
    err_msg = str(data.get("error") or "yt-dlp 下载失败")
    if err_type == "BlockedUrlError":
        raise BlockedUrlError(err_msg)
    if err_type == "RequestError":
        raise RequestError(err_msg)
    if err_type == "DownloadError":
        raise yt_dlp.utils.DownloadError(err_msg)
    raise RuntimeError(err_msg)


def _run_download_cli() -> None:
    payload = json.loads(sys.stdin.read() or "{}")
    cookie_opts = CookieOpts(
        cookiefile=payload.get("cookiefile"),
        cookies_from_browser=payload.get("cookies_from_browser"),
    )
    try:
        with redirect_stdout(sys.stderr), cookie_scope(cookie_opts):
            result = _download_in_process(
                payload["url"],
                payload["outtmpl"],
                max_bytes=int(payload["max_bytes"]),
                max_seconds=float(payload["max_seconds"]),
                proxy_url=payload["proxy_url"],
                audio_only=bool(payload.get("audio_only")),
                audio_format=str(payload.get("audio_format") or "original"),
            )
    except BaseException as exc:
        _cleanup_download_artifacts(payload.get("outtmpl", ""))
        sys.stdout.write(
            json.dumps(
                {
                    "ok": False,
                    "error_type": type(exc).__name__,
                    "error": str(exc),
                }
            )
            + "\n"
        )
        sys.stdout.flush()
        sys.exit(1)
    sys.stdout.write(json.dumps({"ok": True, "result": result}) + "\n")
    sys.stdout.flush()


class _DownloadBudget:
    """Aggregate byte and wall-clock guard shared by all selected formats."""

    def __init__(self, *, max_bytes: int, max_seconds: float) -> None:
        self.max_bytes = max_bytes
        self.deadline = time.monotonic() + max_seconds
        self._bytes_by_file: dict[str, int] = {}

    def check(self, status: dict) -> None:
        if time.monotonic() > self.deadline:
            raise yt_dlp.utils.DownloadError("下载超时")
        if status.get("status") not in {"downloading", "finished"}:
            return
        key = str(status.get("filename") or status.get("tmpfilename") or "current")
        downloaded = int(status.get("downloaded_bytes") or 0)
        expected = int(status.get("total_bytes") or status.get("total_bytes_estimate") or 0)
        self._bytes_by_file[key] = max(self._bytes_by_file.get(key, 0), downloaded)
        other = sum(value for name, value in self._bytes_by_file.items() if name != key)
        if other + max(downloaded, expected) > self.max_bytes:
            raise yt_dlp.utils.DownloadError("文件过大")


def _literal_template_prefix(name: str) -> str:
    """Return literal prefix before the first unescaped '%(' token."""
    out: list[str] = []
    i = 0
    n = len(name)
    while i < n:
        if name[i] == "%":
            if i + 1 < n and name[i + 1] == "%":
                out.append("%")
                i += 2
                continue
            if i + 1 < n and name[i + 1] == "(":
                break
        out.append(name[i])
        i += 1
    return "".join(out)


def _cleanup_download_artifacts(outtmpl: str) -> None:
    template = Path(outtmpl)
    prefix = _literal_template_prefix(template.name)
    if not prefix or not template.parent.is_dir():
        return
    try:
        entries = list(template.parent.iterdir())
    except OSError:
        return
    for path in entries:
        if not path.name.startswith(prefix):
            continue
        try:
            if path.is_file():
                path.unlink(missing_ok=True)
        except OSError:
            pass


def _extract_headers(fmt: dict, info: dict, req_formats: list) -> dict[str, str]:
    raw = fmt.get("http_headers") or info.get("http_headers")
    if not raw and req_formats and isinstance(req_formats[0], dict):
        raw = req_formats[0].get("http_headers")
    if not isinstance(raw, dict):
        return {}
    return {str(k): str(v) for k, v in raw.items() if k and v is not None}


_PROGRESSIVE_PROTOCOLS = {"http", "https"}
_MANIFEST_EXTS = {"m3u8", "mpd"}
_AUDIO_ONLY_EXTS = {"m4a", "mp3", "opus", "aac", "weba", "ogg", "flac", "wav"}


def _norm_codec(value: object) -> str:
    if not isinstance(value, str):
        return ""
    return value.strip().lower()


def _is_none_codec(value: object) -> bool:
    return _norm_codec(value) == "none"


def _has_codec(value: object) -> bool:
    norm = _norm_codec(value)
    return bool(norm and norm != "none")


def _positive_number(value: object) -> bool:
    if isinstance(value, bool) or value is None:
        return False
    try:
        num = float(value)
    except (TypeError, ValueError, OverflowError):
        return False
    return math.isfinite(num) and num > 0


def _format_has_no_audio(fmt: object, info: object = None) -> bool:
    if not isinstance(fmt, dict):
        return False
    info_dict = info if isinstance(info, dict) else {}
    acodec = fmt.get("acodec") or info_dict.get("acodec")
    audio_ext = fmt.get("audio_ext") or info_dict.get("audio_ext")
    if _has_codec(acodec) or _has_codec(audio_ext):
        return False
    if _is_none_codec(acodec) or _is_none_codec(audio_ext):
        return True
    return False


def _format_has_audio(fmt: object, info: object = None) -> bool:
    if not isinstance(fmt, dict):
        return False
    if _format_has_no_audio(fmt, info):
        return False
    info_dict = info if isinstance(info, dict) else {}
    acodec = fmt.get("acodec") or info_dict.get("acodec")
    audio_ext = fmt.get("audio_ext") or info_dict.get("audio_ext")
    if _has_codec(acodec) or _has_codec(audio_ext):
        return True
    ext = str(fmt.get("ext") or info_dict.get("ext") or "").strip().lower().lstrip(".")
    if ext in _AUDIO_ONLY_EXTS:
        return True
    resolution = fmt.get("resolution") or info_dict.get("resolution")
    if isinstance(resolution, str) and resolution.strip().lower() == "audio only":
        return True
    if (
        _positive_number(fmt.get("abr"))
        or _positive_number(info_dict.get("abr"))
        or _positive_number(fmt.get("asr"))
        or _positive_number(info_dict.get("asr"))
    ):
        return True
    return False


def _format_has_video(fmt: object) -> bool:
    if not isinstance(fmt, dict):
        return False
    vcodec = fmt.get("vcodec")
    if _is_none_codec(vcodec) or _format_is_audio_only(fmt):
        return False
    if _has_codec(vcodec) or _has_codec(fmt.get("video_ext")):
        return True
    if (
        _positive_number(fmt.get("height"))
        or _positive_number(fmt.get("width"))
        or _positive_number(fmt.get("vbr"))
        or _positive_number(fmt.get("fps"))
    ):
        return True
    return False


def _format_is_audio_only(fmt: object, info: object = None) -> bool:
    if not isinstance(fmt, dict):
        return False
    info_dict = info if isinstance(info, dict) else {}
    vcodec = fmt.get("vcodec") or info_dict.get("vcodec")
    video_ext = fmt.get("video_ext") or info_dict.get("video_ext")
    if _has_codec(vcodec) or _has_codec(video_ext):
        return False
    if _is_none_codec(vcodec) or _is_none_codec(video_ext):
        return True
    ext = str(fmt.get("ext") or info_dict.get("ext") or "").strip().lower().lstrip(".")
    if ext in _AUDIO_ONLY_EXTS:
        return True
    resolution = fmt.get("resolution") or info_dict.get("resolution")
    if isinstance(resolution, str) and resolution.strip().lower() == "audio only":
        return True
    return False


def _is_non_progressive(url: str | None, fmt: dict | None = None, info: dict | None = None) -> bool:
    if isinstance(url, str) and url:
        if is_hls(url):
            return True
        try:
            parsed = urlparse(url)
        except ValueError:
            return True
        if parsed.scheme not in _PROGRESSIVE_PROTOCOLS or not parsed.hostname:
            return True
        if parsed.path.lower().endswith((".mpd", ".m3u8")):
            return True
    proto = ""
    ext = ""
    if isinstance(fmt, dict):
        proto = str(fmt.get("protocol") or "").strip().lower()
        ext = str(fmt.get("ext") or "").strip().lower().lstrip(".")
    if not proto and isinstance(info, dict):
        proto = str(info.get("protocol") or "").strip().lower()
    if not ext and isinstance(info, dict):
        ext = str(info.get("ext") or "").strip().lower().lstrip(".")
    if ext in _MANIFEST_EXTS:
        return True
    if proto and proto not in _PROGRESSIVE_PROTOCOLS:
        return True
    return False


def _formats_have_audio(formats: list) -> bool:
    return any(_format_has_audio(f) for f in formats)


def _formats_have_separate_audio(formats: list) -> bool:
    return any(
        isinstance(f, dict)
        and not _is_non_progressive(f.get("url"), f)
        and _format_is_audio_only(f)
        and _format_has_audio(f)
        for f in formats
    )


def _pick_preview_format(formats: list) -> tuple[str | None, dict[str, str]]:
    """Find best progressive (video+audio, non-HLS/DASH) stream for in-browser preview."""
    has_any_audio = _formats_have_audio(formats)
    has_separate_audio = _formats_have_separate_audio(formats)
    best = None
    best_score = (-1, -1, -1)
    for f in formats:
        if not isinstance(f, dict):
            continue
        u = f.get("url")
        if not isinstance(u, str) or not u.startswith(("http://", "https://")):
            continue
        if _is_non_progressive(u, f):
            continue
        ext = str(f.get("ext") or "").strip().lower().lstrip(".")
        is_mp4 = 1 if ext in {"mp4", "m4v"} else (0 if ext == "webm" else -1)
        if is_mp4 < 0:
            continue
        vc = f.get("vcodec")
        if _is_none_codec(vc) or _format_is_audio_only(f):
            continue
        if _format_has_video(f) and _format_has_audio(f):
            tier = 2
        elif not _format_has_no_audio(f):
            if has_separate_audio:
                continue
            tier = 1
        elif not has_any_audio:
            tier = 0
        else:
            continue
        try:
            height = int(f.get("height") or 0)
        except (TypeError, ValueError, OverflowError):
            height = 0
        score = (tier, is_mp4, height)
        if score > best_score:
            best_score = score
            best = f
    if not best:
        return None, {}
    raw_h = best.get("http_headers")
    hdrs = {str(k): str(v) for k, v in raw_h.items() if k and v is not None} if isinstance(raw_h, dict) else {}
    return best.get("url"), hdrs


def _short_err(msg: str) -> str:
    line = msg.strip().splitlines()[-1] if msg.strip() else "yt-dlp 解析失败"
    if "ERROR:" in line:
        line = line.split("ERROR:", 1)[-1].strip()
    return redact_text(line, max_len=240)


if __name__ == "__main__":
    _run_download_cli()
