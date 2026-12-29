"""Download a parsed job to disk, then stream it."""

from __future__ import annotations

from http.cookiejar import CookieJar
import logging
import os
from pathlib import Path
import threading
import time
from urllib.parse import urlsplit

import httpx

from .config import (
    DOWNLOAD_DIR,
    DOWNLOAD_TIMEOUT,
    MAX_DOWNLOAD_BYTES,
    MAX_STORAGE_BYTES,
    MOBILE_UA,
    UA,
)
from .cookies import current, httpx_cookie_jar
from .engines.ytdlp import YtDlpEngine
from .jobs import Job, STORE
from .media_content import media_kind
from .media_http import NoStoreCookiePolicy, open_media_response_sync
from .network import ensure_allowed_url, policy_client
from .resources import ResourceBusy
from .urls import ytdlp_url
from .util import hostname_of, is_hls, is_public_platform_url, sanitize_filename

log = logging.getLogger("video_extractor")
DOWNLOAD_DIR.mkdir(parents=True, exist_ok=True)
_MATERIALIZE_LOCK = threading.Lock()
_MAX_REDIRECTS = 20


class DownloadLimitExceeded(RuntimeError):
    pass


class DownloadTimedOut(RuntimeError):
    pass


def cleanup_job_artifacts(job: Job) -> None:
    if job.filepath and Path(job.filepath).is_file():
        return
    stem = sanitize_filename(job.title or "video") + "_" + job.id[:8]
    _cleanup_stem(stem)


def materialize(job: Job) -> Path:
    if job.filepath and Path(job.filepath).is_file() and Path(job.filepath).stat().st_size > 0:
        return Path(job.filepath)
    if not _MATERIALIZE_LOCK.acquire(blocking=False):
        raise ResourceBusy("已有下载正在进行，请稍后重试")
    if not job.lock.acquire(blocking=False):
        _MATERIALIZE_LOCK.release()
        raise ResourceBusy("该任务正在下载，请稍后重试")
    try:
        if job.filepath and Path(job.filepath).is_file() and Path(job.filepath).stat().st_size > 0:
            return Path(job.filepath)

        STORE.cleanup()
        stem = sanitize_filename(job.title or "video") + "_" + job.id[:8]
        outtmpl = str(DOWNLOAD_DIR / (stem.replace("%", "%%") + ".%(ext)s"))
        ydl_target = ytdlp_url(job.page_url)
        ensure_allowed_url(job.page_url)
        if job.direct_url:
            ensure_allowed_url(job.direct_url)
        extra_headers = (job.extra or {}).get("http_headers")
        available = MAX_STORAGE_BYTES - _storage_bytes()
        if available <= 0:
            raise DownloadLimitExceeded("下载目录已达到容量上限")

        path: Path | None = None
        attempted_http = False
        engine = (job.extractor or "yt-dlp").lower()
        opaque_ok = is_public_platform_url(ydl_target)
        if job.direct_url and _can_direct_http_download(job, engine):
            attempted_http = True
            path = _http_download(
                job.direct_url,
                DOWNLOAD_DIR / f"{stem}.{job.ext or 'mp4'}",
                page_url=job.page_url,
                extra_headers=extra_headers,
                max_bytes=min(MAX_DOWNLOAD_BYTES, available),
            )

        if (path is None or not path.is_file()) and opaque_ok:
            # Merging can temporarily retain inputs and output.
            if attempted_http:
                available = MAX_STORAGE_BYTES - _storage_bytes()
            ydl_limit = min(MAX_DOWNLOAD_BYTES, available // 2)
            if ydl_limit <= 0:
                raise DownloadLimitExceeded("下载目录空间不足")
            raw = YtDlpEngine().download_to(
                ydl_target,
                outtmpl,
                max_bytes=ydl_limit,
                max_seconds=DOWNLOAD_TIMEOUT,
            )
            if raw:
                path = Path(raw)

        if path is None or not path.is_file():
            raise RuntimeError("下载失败")
        if path.stat().st_size > MAX_DOWNLOAD_BYTES:
            path.unlink(missing_ok=True)
            raise RuntimeError("文件过大，已取消")
        if _storage_bytes() > MAX_STORAGE_BYTES:
            path.unlink(missing_ok=True)
            raise DownloadLimitExceeded("下载目录已达到容量上限")
        STORE.set_path(job.id, path)
        log.info("download job=%s size=%s", job.id, path.stat().st_size)
        return path
    except BaseException:
        _cleanup_stem(stem if "stem" in locals() else None)
        raise
    finally:
        job.lock.release()
        _MATERIALIZE_LOCK.release()


def _can_direct_http_download(job: Job, engine: str) -> bool:
    if not job.direct_url or job.needs_merge or is_hls(job.direct_url):
        return False
    if engine == "yt-dlp" and (
        current().cookies_from_browser
        or (job.extra or {}).get("cookies_from_browser")
    ):
        return False
    parsed = urlsplit(job.direct_url)
    return (
        parsed.scheme in {"http", "https"}
        and bool(parsed.hostname)
        and not parsed.path.lower().endswith(".mpd")
    )


def _http_download(
    url: str,
    dest: Path,
    page_url: str | None = None,
    extra_headers: dict[str, str] | None = None,
    max_bytes: int = MAX_DOWNLOAD_BYTES,
) -> Path | None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_suffix(dest.suffix + ".part")
    try:
        headers = _dl_headers(url, page_url, extra_headers=extra_headers)
        headers["Accept-Encoding"] = "identity"
        cookies = httpx.Cookies(httpx_cookie_jar())
        deadline = time.monotonic() + DOWNLOAD_TIMEOUT
        with policy_client(
            follow_redirects=False,
            timeout=DOWNLOAD_TIMEOUT,
            cookies=CookieJar(policy=NoStoreCookiePolicy()),
        ) as client:
            try:
                resp = open_media_response_sync(
                    client,
                    url,
                    headers,
                    cookies,
                    max_redirects=_MAX_REDIRECTS,
                    deadline=deadline,
                )
            except TimeoutError as exc:
                raise DownloadTimedOut("下载超时") from exc
            try:
                resp.raise_for_status()
                if resp.status_code != 200:
                    # A fresh full download must not silently publish a partial response.
                    raise ValueError("视频服务器未返回完整文件")
                declared = resp.headers.get("content-length")
                if declared and declared.isdigit() and int(declared) > max_bytes:
                    raise DownloadLimitExceeded("文件过大")
                written = 0
                prefix = bytearray()
                checked_media = False
                with tmp.open("wb") as fh:
                    for chunk in resp.iter_bytes(1024 * 64):
                        if time.monotonic() > deadline:
                            raise DownloadTimedOut("下载超时")
                        written += len(chunk)
                        if written > max_bytes:
                            raise DownloadLimitExceeded("文件过大")
                        if not checked_media:
                            prefix.extend(chunk[:4096 - len(prefix)])
                            if len(prefix) >= 32:
                                kind = media_kind(bytes(prefix), resp.headers.get("content-type", ""))
                                if kind not in {"mp4", "webm", "flv", "ogg"}:
                                    raise ValueError("下载地址未返回单个视频文件")
                                checked_media = True
                        fh.write(chunk)
                if not checked_media and media_kind(bytes(prefix), resp.headers.get("content-type", "")) not in {"mp4", "webm", "flv", "ogg"}:
                    raise ValueError("下载内容为空或不是视频文件")
                if declared and declared.isdigit() and written != int(declared):
                    raise ValueError("视频文件下载不完整")
            finally:
                resp.close()
        tmp.replace(dest)
        return dest
    except (DownloadLimitExceeded, DownloadTimedOut):
        tmp.unlink(missing_ok=True)
        raise
    except Exception:
        tmp.unlink(missing_ok=True)
        return None


def _storage_bytes() -> int:
    try:
        root_str = str(DOWNLOAD_DIR.resolve())
    except OSError:
        return 0
    if not os.path.isdir(root_str):
        return 0
    total = 0
    stack = [root_str]
    while stack:
        current_dir = stack.pop()
        try:
            with os.scandir(current_dir) as it:
                for entry in it:
                    try:
                        if entry.is_dir(follow_symlinks=False):
                            stack.append(entry.path)
                            continue
                        if not entry.is_file(follow_symlinks=False) or entry.name == ".gitkeep":
                            continue
                        total += entry.stat(follow_symlinks=False).st_size
                    except OSError:
                        continue
        except OSError:
            continue
    return total


def _cleanup_stem(stem: str | None) -> None:
    if not stem or not DOWNLOAD_DIR.is_dir():
        return
    prefix = stem + "."
    try:
        entries = list(DOWNLOAD_DIR.iterdir())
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


def _dl_headers(
    url: str,
    page_url: str | None = None,
    extra_headers: dict[str, str] | None = None,
) -> dict[str, str]:
    """Headers CDNs expect for Douyin/Kuaishou progressive MP4 (and yt-dlp overrides)."""
    blob = " ".join(x for x in (url, page_url) if x).lower()
    host = hostname_of(page_url or "") or hostname_of(url)
    if any(k in blob for k in ("kuaishou", "chenzhongtech", "kwai.com", "gifshow")):
        referer = "https://www.kuaishou.com/"
    elif any(k in blob for k in ("goofish", "cloud.video.taobao", "tbvideo")):
        referer = "https://www.goofish.com/"
    elif "iesdouyin" in blob:
        referer = "https://www.iesdouyin.com/"
    elif "douyin" in blob:
        referer = "https://www.douyin.com/"
    elif host:
        referer = f"https://{host}/"
    else:
        referer = "https://www.douyin.com/"
    base = {
        "User-Agent": MOBILE_UA if any(k in blob for k in ("douyin", "iesdouyin", "kuaishou", "chenzhongtech", "kwimgs", "yximgs")) else UA,
        "Accept": "*/*",
        "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.8",
        "Referer": referer,
    }
    if isinstance(extra_headers, dict):
        for k, v in extra_headers.items():
            if k and v and k.lower() not in {"accept-encoding", "host", "content-length"}:
                base[k] = str(v)
    return base

