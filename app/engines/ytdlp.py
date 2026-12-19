"""yt-dlp engine (required). Prefer watermark-free formats for TikTok/Douyin."""

from __future__ import annotations

import io
from pathlib import Path
import math
import time
from typing import Any
from urllib.parse import urlparse

import httpcore
import httpx
import yt_dlp
from yt_dlp.networking.common import Request, RequestHandler, Response
from yt_dlp.networking.exceptions import HTTPError, RequestError, TransportError

from ..config import UA
from ..cookies import current, ytdlp_cookie_opts
from ..egress_proxy import get_egress_proxy, scoped_proxy_env
from ..network import BlockedUrlError, ensure_allowed_url, policy_client, validate_and_resolve_url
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

_FFMPEG_PROTOCOL_WHITELIST = "http,https,tcp,tls,crypto"


class _HttpxByteStream(io.RawIOBase):
    """Readable byte stream backed by a streaming httpx.Response."""

    def __init__(self, response: httpx.Response, client: httpx.Client) -> None:
        self._response = response
        self._client = client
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
            try:
                self._client.close()
            finally:
                super().close()


class _PolicyHttpxResponse(Response):
    """yt-dlp Response adapter backed by an httpx streaming response."""

    def __init__(self, response: httpx.Response, client: httpx.Client) -> None:
        raw_stream = _HttpxByteStream(response, client)
        buffered = io.BufferedReader(raw_stream)
        encoding = (response.headers.get("content-encoding") or "").strip().lower()
        decoded = bool(encoding and encoding != "identity")
        super().__init__(
            fp=buffered,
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


class _PolicyHttpxRH(RequestHandler):
    """yt-dlp RequestHandler enforcing app/network.py URL validation and connect-time IP pinning."""

    RH_NAME = "PolicyHttpx"
    _SUPPORTED_URL_SCHEMES = ("http", "https")
    _SUPPORTED_PROXY_SCHEMES = ("http", "https")

    def _check_extensions(self, extensions: dict[str, Any]) -> None:
        super()._check_extensions(extensions)
        extensions.pop("cookiejar", None)
        extensions.pop("timeout", None)
        extensions.pop("legacy_ssl", None)
        extensions.pop("keep_header_casing", None)

    def _send(self, request: Request) -> Response:
        try:
            validate_and_resolve_url(request.url)
        except BlockedUrlError as exc:
            raise RequestError(f"Blocked by network policy: {exc}", cause=exc) from exc

        headers = dict(self._get_headers(request))
        cookiejar = self._get_cookiejar(request)
        timeout = self._calculate_timeout(request)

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
            timeout=timeout,
            verify=self.verify,
            trust_env=False,
            cookies=cookies.jar if cookies is not None else None,
            event_hooks=extra_hooks or None,
        )

        content: Any = request.data
        if isinstance(content, io.IOBase):
            content = content.read()

        try:
            httpx_req = client.build_request(
                method=request.method,
                url=request.url,
                headers=headers,
                content=content,
            )
            httpx_resp = client.send(httpx_req, stream=True)
        except BlockedUrlError as exc:
            client.close()
            raise RequestError(f"Blocked by network policy: {exc}", cause=exc) from exc
        except (httpx.TimeoutException, httpx.NetworkError, httpcore.NetworkError) as exc:
            client.close()
            raise TransportError(cause=exc) from exc
        except httpx.HTTPError as exc:
            client.close()
            raise RequestError(cause=exc) from exc
        except Exception:
            client.close()
            raise

        adapter = _PolicyHttpxResponse(httpx_resp, client)
        if httpx_resp.status_code >= 400:
            raise HTTPError(adapter)
        return adapter


def _install_policy_request_handler(ydl: Any) -> None:
    """Restrict a YoutubeDL instance to use only _PolicyHttpxRH."""
    if hasattr(ydl, "build_request_director"):
        ydl._request_director = ydl.build_request_director([_PolicyHttpxRH], [])


def _format_for(url: str) -> str:
    host = (urlparse(url).hostname or "").lower()
    if "tiktok.com" in host or "douyin.com" in host or "iesdouyin.com" in host:
        # 'download' is the classic no-watermark TikTok format id
        return "download/best[format_note!*=watermark]/bv*+ba/b"
    return "bv*[ext=mp4]+ba[ext=m4a]/bv*+ba/best"


def _ydl_opts(
    url: str,
    *,
    download: bool = False,
    outtmpl: str | None = None,
    proxy_url: str | None = None,
) -> dict:
    opts: dict = {
        "quiet": True,
        "no_warnings": True,
        "noprogress": True,
        "noplaylist": True,
        "skip_download": not download,
        "format": _format_for(url),
        "merge_output_format": "mp4",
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
        acodec = fmt.get("acodec") or info.get("acodec")
        has_audio_in_formats = _formats_have_audio(formats)
        video_only_with_audio_available = (
            not _is_none_codec(vcodec)
            and ((_is_none_codec(acodec) and has_audio_in_formats)
                 or (not _has_codec(acodec) and _formats_have_separate_audio(formats)))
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

    def download_to(
        self,
        url: str,
        outtmpl: str,
        *,
        max_bytes: int,
        max_seconds: float,
    ) -> str | None:
        ensure_allowed_url(url)
        proxy = get_egress_proxy()
        opts = _ydl_opts(url, download=True, outtmpl=outtmpl, proxy_url=proxy.proxy_url)
        opts["skip_download"] = False
        budget = _DownloadBudget(max_bytes=max_bytes, max_seconds=max_seconds)
        opts["max_filesize"] = max_bytes
        opts["progress_hooks"] = [budget.check]
        try:
            with scoped_proxy_env(proxy.proxy_url):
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
        except BaseException:
            _cleanup_download_artifacts(outtmpl)
            raise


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


def _format_has_audio(fmt: object) -> bool:
    if not isinstance(fmt, dict):
        return False
    acodec = fmt.get("acodec")
    if _is_none_codec(acodec):
        return False
    if _has_codec(acodec) or _has_codec(fmt.get("audio_ext")):
        return True
    ext = str(fmt.get("ext") or "").strip().lower().lstrip(".")
    if ext in _AUDIO_ONLY_EXTS:
        return True
    resolution = fmt.get("resolution")
    if isinstance(resolution, str) and resolution.strip().lower() == "audio only":
        return True
    if _positive_number(fmt.get("abr")) or _positive_number(fmt.get("asr")):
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
        ac = f.get("acodec")
        if _is_none_codec(vc) or _format_is_audio_only(f):
            continue
        if _format_has_video(f) and _format_has_audio(f):
            tier = 2
        elif not _is_none_codec(ac):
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
