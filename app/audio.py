"""Public audio extraction helpers: format sniffing, direct probing, and safe ffmpeg remuxing."""

from __future__ import annotations

import atexit
from http.cookiejar import CookieJar, DefaultCookiePolicy
import logging
import os
from pathlib import Path
import re
import shutil
import subprocess
import threading
import time
from urllib.parse import unquote, urlsplit

import httpx

from .config import (
    DOWNLOAD_DIR,
    DOWNLOAD_TIMEOUT,
    MAX_DOWNLOAD_BYTES,
    MAX_STORAGE_BYTES,
    UA,
)
from .cookies import current, httpx_cookie_jar
from .engines.ytdlp import YtDlpEngine
from .jobs import Job
from .media_content import parse_content_range
from .network import ensure_allowed_url, ensure_allowed_url_static, policy_client
from .resources import ResourceBusy
from .urls import ytdlp_url
from .util import hostname_of, is_hls, is_public_platform_url, platform_of, sanitize_filename

log = logging.getLogger("video_extractor")

AUDIO_EXTENSIONS: tuple[str, ...] = ("m4a", "mp3", "opus", "aac", "ogg", "weba", "flac", "wav")
AUDIO_OUTPUT_FORMATS: tuple[str, ...] = ("original", "m4a", "mp3")

AUDIO_CONTENT_TYPES: dict[str, str] = {
    "m4a": "audio/mp4",
    "mp3": "audio/mpeg",
    "opus": "audio/ogg",
    "ogg": "audio/ogg",
    "weba": "audio/webm",
    "webm": "audio/webm",
    "aac": "audio/aac",
    "flac": "audio/flac",
    "wav": "audio/wav",
}

_M4A_BRANDS = frozenset({b"M4A ", b"M4B ", b"M4P "})
_MP4_BRANDS = frozenset({b"isom", b"iso2", b"iso5", b"iso6", b"mp41", b"mp42", b"dash"})
_SNIFF_BYTES = 4096
_DIRECT_PROBE_TIMEOUT = 12.0
_FFMPEG_DEFAULT_TIMEOUT = 180.0
_DOWNLOAD_LOCK = threading.Lock()
_FFMPEG_SAFE_STEM_RE = re.compile(r"[^A-Za-z0-9._-]+")
_PROBE_LIMITS = httpx.Limits(
    max_connections=8,
    max_keepalive_connections=4,
    keepalive_expiry=30.0,
)
_PROBE_CLIENT: httpx.Client | None = None
_PROBE_CLIENT_LOCK = threading.Lock()


class _NoStoreCookiePolicy(DefaultCookiePolicy):
    """Prevent the shared direct-audio probe client from storing or sending any cookies."""

    def set_ok(self, cookie, request) -> bool:
        return False

    def return_ok(self, cookie, request) -> bool:
        return False


def _get_probe_client() -> httpx.Client:
    global _PROBE_CLIENT
    with _PROBE_CLIENT_LOCK:
        if _PROBE_CLIENT is None or getattr(_PROBE_CLIENT, "is_closed", False):
            _PROBE_CLIENT = policy_client(
                follow_redirects=True,
                timeout=_DIRECT_PROBE_TIMEOUT,
                trust_env=False,
                limits=_PROBE_LIMITS,
                cookies=CookieJar(policy=_NoStoreCookiePolicy()),
            )
        return _PROBE_CLIENT


def close_probe_client() -> None:
    """Close the shared direct-audio probe HTTP client."""
    global _PROBE_CLIENT
    with _PROBE_CLIENT_LOCK:
        client, _PROBE_CLIENT = _PROBE_CLIENT, None
    if client is not None and not getattr(client, "is_closed", False):
        client.close()


atexit.register(close_probe_client)


def normalize_audio_format(raw: str | None) -> str:
    fmt = (raw or "original").strip().lower()
    if fmt not in AUDIO_OUTPUT_FORMATS:
        raise ValueError("不支持的音频格式，仅支持 original / m4a / mp3")
    return fmt


def ffmpeg_available() -> bool:
    return bool(shutil.which("ffmpeg"))


def audio_mime_for(ext_or_suffix: str | None) -> str:
    ext = (ext_or_suffix or "").strip().lower().lstrip(".")
    return AUDIO_CONTENT_TYPES.get(ext, "application/octet-stream")


def _looks_like_mp3_frame(prefix: bytes) -> bool:
    if len(prefix) < 4 or prefix[0] != 0xFF or (prefix[1] & 0xE0) != 0xE0:
        return False
    version = (prefix[1] >> 3) & 0x03
    layer = (prefix[1] >> 1) & 0x03
    bitrate_idx = (prefix[2] >> 4) & 0x0F
    sample_rate_idx = (prefix[2] >> 2) & 0x03
    # Reject reserved MPEG version, reserved layer (00), free/bad bitrate (1111), reserved sample rate (11).
    return version != 0x01 and layer != 0x00 and bitrate_idx != 0x0F and sample_rate_idx != 0x03


def _looks_like_adts_aac(prefix: bytes) -> bool:
    if len(prefix) < 4 or prefix[0] != 0xFF or (prefix[1] & 0xF6) != 0xF0:
        return False
    sample_rate_idx = (prefix[2] >> 2) & 0x0F
    return sample_rate_idx != 0x0F


def audio_kind(prefix: bytes, content_type: str = "", *, allow_video_container: bool = False) -> str | None:
    """Bounded prefix recognition for audio streams (never certifies complete playback)."""
    mime = content_type.split(";", 1)[0].strip().lower()
    if any(token in mime for token in ("html", "json", "xml")) or mime.startswith(("text/", "image/")):
        return None
    text = prefix.decode("utf-8", errors="replace").lstrip("\ufeff \t\r\n")
    if text.startswith("#EXTM3U"):
        return "hls"
    if re.match(r"^(?:<\?xml[^>]*>\s*)?<(?:[\w]+:)?MPD(?:\s|>)", text):
        return "dash"
    if text.startswith(("<", "{", "[")):
        return None
    if prefix.startswith(b"ID3") or _looks_like_mp3_frame(prefix):
        return "mp3"
    if prefix.startswith(b"fLaC"):
        return "flac"
    if prefix.startswith(b"OggS"):
        return "ogg"
    if len(prefix) >= 12 and prefix[:4] == b"RIFF" and prefix[8:12] == b"WAVE":
        return "wav"
    if prefix.startswith(b"\x1aE\xdf\xa3"):
        if mime.startswith("audio/") or allow_video_container:
            return "weba" if mime == "audio/webm" else "webm"
        if mime.startswith("video/"):
            return "video-webm"
        return "weba"
    if len(prefix) >= 12 and prefix[4:8] == b"ftyp":
        size = int.from_bytes(prefix[:4], "big")
        if size >= 8 or (size == 1 and len(prefix) >= 16):
            brand = prefix[8:12]
            if brand in _M4A_BRANDS or mime.startswith("audio/"):
                return "m4a"
            if brand in _MP4_BRANDS:
                return "m4a" if allow_video_container else "video-mp4"
    if _looks_like_adts_aac(prefix):
        return "aac"
    return None


def _is_direct_audio_url(url: str) -> str | None:
    try:
        parsed = urlsplit(url)
    except ValueError:
        return None
    if parsed.scheme not in {"http", "https"} or not parsed.hostname:
        return None
    path = parsed.path.lower()
    for ext in AUDIO_EXTENSIONS:
        if path.endswith(f".{ext}"):
            return ext
    return None


def _title_from_url(url: str, fallback: str = "audio") -> str:
    try:
        name = Path(unquote(urlsplit(url).path)).stem
    except (ValueError, OSError):
        return fallback
    cleaned = name.strip()
    return sanitize_filename(cleaned) if cleaned else fallback


def probe_direct_audio(url: str) -> dict | None:
    """Validate direct audio file URLs (.mp3/.m4a/.opus/.ogg/.flac/.wav/.aac/.weba)."""
    hint_ext = _is_direct_audio_url(url)
    if not hint_ext:
        return None
    ensure_allowed_url_static(url)
    headers = {
        "User-Agent": UA,
        "Accept": "audio/*,*/*;q=0.8",
        "Accept-Encoding": "identity",
        "Range": f"bytes=0-{_SNIFF_BYTES - 1}",
    }
    client = _get_probe_client()
    with client.stream("GET", url, headers=headers) as resp:
        if resp.status_code not in {200, 206}:
            return None
        content_range = resp.headers.get("content-range", "").strip()
        expected = None
        if resp.status_code == 206:
            # Some CDNs use "unknown" for an unspecified complete length.
            if content_range.endswith("/unknown"):
                content_range = content_range.removesuffix("unknown") + "*"
            bounds = parse_content_range(content_range)
            if bounds is None or bounds[0] != 0 or bounds[1] >= _SNIFF_BYTES:
                return None
            expected, filesize = bounds[1] + 1, bounds[2]
        else:
            declared = resp.headers.get("content-length", "")
            filesize = int(declared) if len(declared) <= 20 and declared.isascii() and declared.isdigit() else None
        prefix = bytearray()
        read_bytes = 0
        for chunk in resp.iter_bytes(4096):
            if not chunk:
                continue
            read_bytes += len(chunk)
            if len(prefix) < _SNIFF_BYTES:
                prefix.extend(chunk[: _SNIFF_BYTES - len(prefix)])
            if resp.status_code == 200:
                if len(prefix) >= _SNIFF_BYTES:
                    break
            elif expected is not None and read_bytes > expected:
                return None
        if expected is not None and read_bytes != expected:
            return None
        kind = audio_kind(bytes(prefix), resp.headers.get("content-type", ""))
        if kind not in AUDIO_EXTENSIONS and kind != "webm":
            return None
        ext = "m4a" if kind == "m4a" else (hint_ext if kind == "ogg" and hint_ext == "opus" else kind)
        final_url = str(resp.url)
        return {
            "ok": True,
            "media_type": "audio",
            "title": _title_from_url(final_url),
            "ext": ext,
            "source_ext": ext,
            "filesize": filesize,
            "thumbnail": None,
            "extractor": "direct-audio",
            "platform": platform_of(url) or hostname_of(url),
            "direct_url": final_url,
            "page_url": url,
            "audio_only": True,
            "needs_ffmpeg": False,
            "preview_available": True,
            "http_headers": {},
            "_url_policy_checked": True,
        }


def _storage_bytes() -> int:
    total = 0
    stack: list[str | os.PathLike[str]] = [DOWNLOAD_DIR.resolve()]
    while stack:
        current_dir = stack.pop()
        try:
            with os.scandir(current_dir) as it:
                for entry in it:
                    try:
                        if entry.is_dir(follow_symlinks=False):
                            stack.append(entry.path)
                        elif entry.is_file(follow_symlinks=False) and entry.name != ".gitkeep":
                            total += entry.stat(follow_symlinks=False).st_size
                    except OSError:
                        continue
        except OSError:
            continue
    return total


def _cleanup_prefix(prefix: str | None) -> None:
    if not prefix or not DOWNLOAD_DIR.is_dir():
        return
    try:
        entries = list(DOWNLOAD_DIR.iterdir())
    except OSError:
        return
    for path in entries:
        if path.name.startswith(prefix):
            try:
                if path.is_file():
                    path.unlink(missing_ok=True)
            except OSError:
                pass


def cleanup_audio_artifacts(job: Job) -> None:
    if job.filepath and Path(job.filepath).is_file():
        return
    stem = _safe_audio_stem(job)
    _cleanup_prefix(stem)


def _safe_audio_stem(job: Job) -> str:
    raw = sanitize_filename(job.title or "audio")
    compact = _FFMPEG_SAFE_STEM_RE.sub("_", raw).strip("._") or "audio"
    return f"audio_{compact[:48]}_{job.id[:8]}"


def _dl_headers(url: str, page_url: str | None, extra_headers: dict[str, str] | None) -> dict[str, str]:
    host = hostname_of(page_url or "") or hostname_of(url)
    base = {
        "User-Agent": UA,
        "Accept": "*/*",
        "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.8",
        "Referer": f"https://{host}/" if host else "",
    }
    if not base["Referer"]:
        base.pop("Referer")
    if isinstance(extra_headers, dict):
        for k, v in extra_headers.items():
            if k and v and k.lower() not in {"accept-encoding", "host", "content-length"}:
                base[k] = str(v)
    return base


def _http_download_audio(
    url: str,
    dest: Path,
    *,
    page_url: str | None = None,
    extra_headers: dict[str, str] | None = None,
    max_bytes: int = MAX_DOWNLOAD_BYTES,
    allow_video_container: bool = False,
) -> Path | None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_suffix(dest.suffix + ".part")
    try:
        headers = _dl_headers(url, page_url, extra_headers)
        headers["Accept-Encoding"] = "identity"
        cookies = httpx.Cookies(httpx_cookie_jar())

        def apply_cookie_scope(request: httpx.Request) -> None:
            request.headers.pop("Cookie", None)
            cookies.set_cookie_header(request)

        deadline = time.monotonic() + DOWNLOAD_TIMEOUT
        accepted = set(AUDIO_EXTENSIONS) | {"webm"}
        if allow_video_container:
            accepted |= {"video-mp4", "video-webm"}

        with policy_client(
            follow_redirects=True,
            timeout=DOWNLOAD_TIMEOUT,
            headers=headers,
            cookies=cookies.jar,
            event_hooks={"request": [apply_cookie_scope]},
        ) as client:
            with client.stream("GET", url) as resp:
                resp.raise_for_status()
                if resp.status_code != 200:
                    raise ValueError("音频服务器未返回完整文件")
                declared = resp.headers.get("content-length")
                if declared and declared.isdigit() and int(declared) > max_bytes:
                    raise RuntimeError("文件过大")
                written = 0
                prefix = bytearray()
                checked = False
                with tmp.open("wb") as fh:
                    for chunk in resp.iter_bytes(64 * 1024):
                        if time.monotonic() > deadline:
                            raise TimeoutError("下载超时")
                        written += len(chunk)
                        if written > max_bytes:
                            raise RuntimeError("文件过大")
                        if not checked:
                            prefix.extend(chunk[: _SNIFF_BYTES - len(prefix)])
                            if len(prefix) >= 32:
                                kind = audio_kind(
                                    bytes(prefix),
                                    resp.headers.get("content-type", ""),
                                    allow_video_container=allow_video_container,
                                )
                                if kind not in accepted:
                                    raise ValueError("下载地址未返回受支持的音频文件")
                                checked = True
                        fh.write(chunk)
                if not checked:
                    kind = audio_kind(
                        bytes(prefix),
                        resp.headers.get("content-type", ""),
                        allow_video_container=allow_video_container,
                    )
                    if kind not in accepted:
                        raise ValueError("下载内容为空或不是音频文件")
                if declared and declared.isdigit() and written != int(declared):
                    raise ValueError("音频文件下载不完整")
        tmp.replace(dest)
        return dest
    except (TimeoutError, RuntimeError):
        tmp.unlink(missing_ok=True)
        raise
    except Exception:
        tmp.unlink(missing_ok=True)
        return None


def _run_ffmpeg(cmd: list[str], dest: Path, *, max_bytes: int, timeout: float) -> None:
    try:
        proc = subprocess.run(
            cmd,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
            text=True,
            timeout=max(5.0, float(timeout)),
            check=False,
        )
    except subprocess.TimeoutExpired as exc:
        dest.unlink(missing_ok=True)
        raise TimeoutError("音频提取超时") from exc
    if proc.returncode != 0 or not dest.is_file() or dest.stat().st_size <= 0:
        dest.unlink(missing_ok=True)
        detail = (proc.stderr or "").strip().splitlines()
        raise RuntimeError(detail[-1][:200] if detail else "ffmpeg 提取音频失败")
    if dest.stat().st_size > max_bytes:
        dest.unlink(missing_ok=True)
        raise RuntimeError("提取后的音频文件过大")


def extract_audio_from_file(
    src: Path,
    dest: Path,
    target_format: str,
    *,
    max_bytes: int = MAX_DOWNLOAD_BYTES,
    timeout: float = _FFMPEG_DEFAULT_TIMEOUT,
) -> Path:
    """Extract or transcode audio from a local media file using ffmpeg (no shell, no network)."""
    ffmpeg_bin = shutil.which("ffmpeg")
    if not ffmpeg_bin:
        raise RuntimeError("当前环境未安装 ffmpeg，无法从视频剥离或转码音频")
    fmt = normalize_audio_format(target_format)
    if fmt == "original":
        fmt = dest.suffix.lstrip(".").lower() or "m4a"
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp_dest = dest.with_name(f"{dest.stem}.ffmpeg{dest.suffix}")
    base = [ffmpeg_bin, "-nostdin", "-y", "-hide_banner", "-loglevel", "error", "-i", str(src), "-vn"]
    try:
        if fmt == "mp3":
            _run_ffmpeg(
                base + ["-c:a", "libmp3lame", "-q:a", "2", str(tmp_dest)],
                tmp_dest,
                max_bytes=max_bytes,
                timeout=timeout,
            )
        else:
            try:
                _run_ffmpeg(
                    base + ["-c:a", "copy", "-movflags", "+faststart", str(tmp_dest)],
                    tmp_dest,
                    max_bytes=max_bytes,
                    timeout=timeout,
                )
            except RuntimeError:
                _run_ffmpeg(
                    base + ["-c:a", "aac", "-b:a", "192k", "-movflags", "+faststart", str(tmp_dest)],
                    tmp_dest,
                    max_bytes=max_bytes,
                    timeout=timeout,
                )
        tmp_dest.replace(dest)
        return dest
    except BaseException:
        tmp_dest.unlink(missing_ok=True)
        raise


def materialize_audio(job: Job) -> Path:
    """Download and (when needed) extract/transcode an audio job to disk."""
    if job.filepath and Path(job.filepath).is_file() and Path(job.filepath).stat().st_size > 0:
        return Path(job.filepath)
    if not _DOWNLOAD_LOCK.acquire(blocking=False):
        raise ResourceBusy("已有音频下载正在进行，请稍后重试")
    if not job.lock.acquire(blocking=False):
        _DOWNLOAD_LOCK.release()
        raise ResourceBusy("该音频任务正在下载，请稍后重试")
    stem = _safe_audio_stem(job)
    src_path: Path | None = None
    out_path: Path | None = None
    try:
        if job.filepath and Path(job.filepath).is_file() and Path(job.filepath).stat().st_size > 0:
            return Path(job.filepath)
        ensure_allowed_url(job.page_url)
        if job.direct_url:
            ensure_allowed_url(job.direct_url)
        extra = job.extra or {}
        target_format = normalize_audio_format(extra.get("requested_format"))
        source_ext = (extra.get("source_ext") or job.ext or "m4a").lstrip(".").lower()
        audio_only = bool(extra.get("audio_only"))
        needs_ffmpeg = bool(extra.get("needs_ffmpeg"))
        if needs_ffmpeg and not ffmpeg_available():
            if target_format == "mp3":
                raise RuntimeError("当前环境未安装 ffmpeg，暂不支持转码为 MP3；请改选「原声直出」")
            raise RuntimeError("该平台仅提供音视频混合流，且本机未安装 ffmpeg，暂无法剥离纯音频")

        available = MAX_STORAGE_BYTES - _storage_bytes()
        if available <= 0:
            raise RuntimeError("下载目录已达到容量上限")
        max_bytes = min(MAX_DOWNLOAD_BYTES, available // 2 if needs_ffmpeg else available)
        if max_bytes <= 0:
            raise RuntimeError("下载目录空间不足")

        src_dest = DOWNLOAD_DIR / f"{stem}_src.{source_ext}"
        engine = (job.extractor or "yt-dlp").lower()
        extra_headers = extra.get("http_headers")
        can_direct = bool(
            job.direct_url
            and not is_hls(job.direct_url)
            and not urlsplit(job.direct_url).path.lower().endswith(".mpd")
            and not (engine == "yt-dlp" and (current().cookies_from_browser or extra.get("cookies_from_browser")))
        )
        if can_direct and job.direct_url:
            src_path = _http_download_audio(
                job.direct_url,
                src_dest,
                page_url=job.page_url,
                extra_headers=extra_headers,
                max_bytes=max_bytes,
                allow_video_container=needs_ffmpeg or (audio_only and engine != "direct-audio"),
            )

        if (src_path is None or not src_path.is_file()) and engine != "direct-audio":
            ydl_target = ytdlp_url(job.page_url)
            if is_public_platform_url(ydl_target):
                outtmpl = str(DOWNLOAD_DIR / (f"{stem}_src".replace("%", "%%") + ".%(ext)s"))
                raw = YtDlpEngine().download_audio_to(
                    ydl_target,
                    outtmpl,
                    target_format=target_format,
                    max_bytes=max_bytes,
                    max_seconds=DOWNLOAD_TIMEOUT,
                )
                if raw:
                    src_path = Path(raw)

        if src_path is None or not src_path.is_file():
            raise RuntimeError("音频下载失败")

        if needs_ffmpeg:
            final_ext = "mp3" if target_format == "mp3" else "m4a"
            final_dest = DOWNLOAD_DIR / f"{stem}.{final_ext}"
            out_path = extract_audio_from_file(
                src_path,
                final_dest,
                final_ext,
                max_bytes=MAX_DOWNLOAD_BYTES,
                timeout=DOWNLOAD_TIMEOUT,
            )
            src_path.unlink(missing_ok=True)
            src_path = None
        else:
            out_path = src_path
            src_path = None

        if out_path.stat().st_size > MAX_DOWNLOAD_BYTES:
            out_path.unlink(missing_ok=True)
            raise RuntimeError("文件过大，已取消")
        if _storage_bytes() > MAX_STORAGE_BYTES:
            out_path.unlink(missing_ok=True)
            raise RuntimeError("下载目录已达到容量上限")
        job.ext = out_path.suffix.lstrip(".").lower() or job.ext
        log.info("audio download job=%s size=%s ext=%s", job.id, out_path.stat().st_size, job.ext)
        return out_path
    except BaseException:
        if src_path is not None:
            src_path.unlink(missing_ok=True)
        if out_path is not None:
            out_path.unlink(missing_ok=True)
        _cleanup_prefix(stem)
        raise
    finally:
        job.lock.release()
        _DOWNLOAD_LOCK.release()
