"""videofetch / videodl engine. Restricted to public UGC clients only."""

from __future__ import annotations

import logging

from ..config import DOWNLOAD_DIR, VIDEOFETCH_ALLOW
from ..cookies import current, httpx_cookie_jar
from ..egress_proxy import get_egress_proxy, scoped_proxy_env
from ..network import BlockedUrlError, ensure_allowed_url
from ..redaction import redact_exception
from ..urls import is_kuaishou, ytdlp_url
from ..util import looks_like_login_error, platform_of

log = logging.getLogger("video_extractor")

KUAISHOU_COOKIE_DOMAINS = (
    "kuaishou.com",
    "kuaishouapp.com",
    "chenzhongtech.com",
    "kwai.com",
    "gifshow.com",
)

_CLIENT = None
_IMPORT_ERROR = None

try:
    from videodl.videodl import VideoClient
except Exception as exc:  # pragma: no cover
    VideoClient = None  # type: ignore
    _IMPORT_ERROR = exc


def _client():
    global _CLIENT
    if _CLIENT is None:
        if VideoClient is None:
            raise RuntimeError(f"videofetch 不可用: {_IMPORT_ERROR}")
        init_cfg = {
            name: {
                "disable_print": True,
                "work_dir": str(DOWNLOAD_DIR),
                "max_retries": 2,
            }
            for name in VIDEOFETCH_ALLOW
        }
        _CLIENT = VideoClient(
            allowed_video_sources=list(VIDEOFETCH_ALLOW),
            init_video_clients_cfg=init_cfg,
        )
    return _CLIENT


def _overrides() -> dict:
    try:
        jar = httpx_cookie_jar(current(), domains=KUAISHOU_COOKIE_DOMAINS)
    except ValueError as exc:
        log.warning("videofetch ignore invalid cookies: %s", redact_exception(exc))
        return {}
    if len(jar) > 0:
        return {"cookies": jar}
    return {}


def _configure_session_proxies(target, proxy_url: str) -> None:
    """Attach validating egress proxy to any underlying requests.Session objects."""
    proxies = {"http": proxy_url, "https": proxy_url}
    sess = getattr(target, "session", None)
    if sess is not None and hasattr(sess, "proxies"):
        try:
            sess.proxies.update(proxies)
        except Exception:
            try:
                sess.proxies = dict(proxies)
            except Exception:
                pass
    clients = getattr(target, "video_clients", None)
    if isinstance(clients, dict):
        for sub in clients.values():
            _configure_session_proxies(sub, proxy_url)


class VideofetchEngine:
    stage = 20
    name = "videofetch"

    def available(self) -> bool:
        return VideoClient is not None

    def version(self) -> str:
        try:
            import videodl

            return getattr(videodl, "__version__", "0.9.1")
        except Exception:
            return "0.9.1"

    def extract(self, url: str) -> dict:
        try:
            ensure_allowed_url(url)
            proxy = get_egress_proxy()
            with scoped_proxy_env(proxy.proxy_url):
                if is_kuaishou(url):
                    infos = self._kuaishou_requests(url, proxy_url=proxy.proxy_url)
                else:
                    # VideoClient.parsefromurl(url) does not accept request_overrides.
                    client = _client()
                    _configure_session_proxies(client, proxy.proxy_url)
                    infos = client.parsefromurl(url)
        except BlockedUrlError as exc:
            return {"ok": False, "error": str(exc)[:240]}
        except Exception as exc:
            msg = str(exc)
            if looks_like_login_error(msg):
                return {"ok": False, "error": "needs cookie", "needs_cookie": True}
            return {"ok": False, "error": (msg or "videofetch 解析失败")[:240]}

        if not infos:
            return {"ok": False, "error": "videofetch 未返回结果"}

        info = None
        for item in infos:
            if getattr(item, "err_msg", None) and looks_like_login_error(item.err_msg):
                return {"ok": False, "error": "needs cookie", "needs_cookie": True}
            if getattr(item, "with_valid_download_url", False):
                info = item
                break
        if info is None:
            err = getattr(infos[0], "err_msg", "") or "videofetch 未找到直链"
            if looks_like_login_error(err):
                return {"ok": False, "error": "needs cookie", "needs_cookie": True}
            return {"ok": False, "error": str(err)[:240]}

        source = str(getattr(info, "source", "") or "videofetch")
        title = getattr(info, "title", "") or "video"
        ext = (getattr(info, "ext", None) or "mp4").lstrip(".")
        direct = getattr(info, "download_url", None)
        if direct is not None and not isinstance(direct, str):
            direct_url = None
            needs_merge = True
        else:
            direct_url = direct or None
            needs_merge = not bool(direct_url)
        thumb = getattr(info, "cover_url", None)
        return {
            "ok": True,
            "title": title,
            "ext": ext or "mp4",
            "filesize": None,
            "thumbnail": thumb if isinstance(thumb, str) else None,
            "extractor": self.name,
            "extractor_key": source,
            "platform": platform_of(url, source.replace("VideoClient", "")),
            "direct_url": direct_url,
            "needs_merge": needs_merge,
            "page_url": url,
        }

    def _kuaishou_requests(self, url: str, *, proxy_url: str | None = None):
        """Skip DrissionPage (headless) — it is what timed out in smoke tests."""
        from videodl.modules.sources.kuaishou import KuaishouVideoClient

        page = ytdlp_url(url)
        ks = KuaishouVideoClient(
            disable_print=True,
            work_dir=str(DOWNLOAD_DIR),
            max_retries=2,
        )
        effective_proxy = proxy_url or get_egress_proxy().proxy_url
        _configure_session_proxies(ks, effective_proxy)
        overrides = _overrides()
        overrides_with_proxy = dict(overrides)
        overrides_with_proxy["proxies"] = {"http": effective_proxy, "https": effective_proxy}
        return ks._parsefromurlusingrequests(page, request_overrides=overrides_with_proxy)

    def download_to(self, url: str, dest_dir: str) -> str | None:
        ensure_allowed_url(url)
        proxy = get_egress_proxy()
        with scoped_proxy_env(proxy.proxy_url):
            if is_kuaishou(url):
                infos = self._kuaishou_requests(url, proxy_url=proxy.proxy_url)
                if not infos:
                    return None
                from videodl.modules.sources.kuaishou import KuaishouVideoClient

                ks = KuaishouVideoClient(disable_print=True, work_dir=dest_dir, max_retries=2)
                _configure_session_proxies(ks, proxy.proxy_url)
                ks.download(infos)
                for info in infos:
                    path = getattr(info, "save_path", None)
                    if path:
                        return str(path)
                return None
            client = _client()
            _configure_session_proxies(client, proxy.proxy_url)
            infos = client.parsefromurl(url)
            if not infos:
                return None
            client.download(infos)
            for info in infos:
                path = getattr(info, "save_path", None)
                if path:
                    return str(path)
            return None
