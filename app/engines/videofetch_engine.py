"""videofetch / videodl engine. Restricted to public UGC clients only."""

from __future__ import annotations

from contextlib import redirect_stdout
import json
import logging
import os
from pathlib import Path
import subprocess
import sys

from ..config import DOWNLOAD_DIR, VIDEOFETCH_ALLOW
from ..cookies import CookieOpts, cookie_scope, current, httpx_cookie_jar
from ..egress_proxy import get_egress_proxy, proxy_subprocess_env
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
    """Attach validating egress proxy to any underlying requests.Session objects (fail closed)."""
    proxies = {"http": proxy_url, "https": proxy_url}
    sess = getattr(target, "session", None)
    if sess is not None:
        if not hasattr(sess, "proxies"):
            raise RuntimeError("videofetch session does not support proxies configuration")
        update = getattr(sess.proxies, "update", None)
        if callable(update):
            update(proxies)
        else:
            sess.proxies = dict(proxies)
        if hasattr(sess, "trust_env"):
            sess.trust_env = False
    clients = getattr(target, "video_clients", None)
    if isinstance(clients, dict):
        for sub in clients.values():
            _configure_session_proxies(sub, proxy_url)


_REAL_CLIENT_FN = _client


def _has_inprocess_test_stub(url: str) -> bool:
    if _client is not _REAL_CLIENT_FN:
        return True
    if is_kuaishou(url):
        mod = sys.modules.get("videodl.modules.sources.kuaishou")
        if mod is not None and getattr(mod, "__file__", None) is None:
            return True
    return False


def _run_videofetch_subprocess(action: str, payload: dict, proxy_url: str, timeout: float = 60.0) -> dict:
    """Run videofetch action in an isolated subprocess with proxy_subprocess_env."""
    cookie_opts = current()
    req = dict(payload)
    req["action"] = action
    req["proxy_url"] = proxy_url
    req["cookiefile"] = cookie_opts.cookiefile
    req["cookies_from_browser"] = cookie_opts.cookies_from_browser
    child_env = proxy_subprocess_env(proxy_url)
    repo_root = str(Path(__file__).resolve().parents[2])
    existing_pypath = child_env.get("PYTHONPATH")
    child_env["PYTHONPATH"] = f"{repo_root}{os.pathsep}{existing_pypath}" if existing_pypath else repo_root
    proc = subprocess.run(
        [sys.executable, "-m", "app.engines.videofetch_engine"],
        input=json.dumps(req),
        capture_output=True,
        text=True,
        timeout=timeout,
        env=child_env,
        check=False,
    )
    raw_out = (proc.stdout or "").strip()
    if not raw_out:
        err = (proc.stderr or f"videofetch 子进程失败 (exit={proc.returncode})").strip()
        raise RuntimeError(err[:240])
    try:
        return json.loads(raw_out.splitlines()[-1])
    except json.JSONDecodeError as exc:
        raise RuntimeError((proc.stderr or raw_out)[:240]) from exc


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
            if _has_inprocess_test_stub(url):
                return self._extract_in_process(url, proxy_url=proxy.proxy_url)
            return _run_videofetch_subprocess("extract", {"url": url}, proxy.proxy_url)
        except BlockedUrlError as exc:
            return {"ok": False, "error": str(exc)[:240]}
        except Exception as exc:
            msg = str(exc)
            if looks_like_login_error(msg):
                return {"ok": False, "error": "needs cookie", "needs_cookie": True}
            return {"ok": False, "error": (msg or "videofetch 解析失败")[:240]}

    def _extract_in_process(self, url: str, *, proxy_url: str) -> dict:
        try:
            if is_kuaishou(url):
                infos = self._kuaishou_requests(url, proxy_url=proxy_url)
            else:
                # VideoClient.parsefromurl(url) does not accept request_overrides.
                client = _client()
                _configure_session_proxies(client, proxy_url)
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
        if _has_inprocess_test_stub(url):
            return self._download_in_process(url, dest_dir, proxy_url=proxy.proxy_url)
        res = _run_videofetch_subprocess(
            "download",
            {"url": url, "dest_dir": dest_dir},
            proxy.proxy_url,
        )
        if not res.get("ok"):
            raise RuntimeError(str(res.get("error") or "videofetch 下载失败"))
        return res.get("path")

    def _download_in_process(self, url: str, dest_dir: str, *, proxy_url: str) -> str | None:
        if is_kuaishou(url):
            infos = self._kuaishou_requests(url, proxy_url=proxy_url)
            if not infos:
                return None
            from videodl.modules.sources.kuaishou import KuaishouVideoClient

            ks = KuaishouVideoClient(disable_print=True, work_dir=dest_dir, max_retries=2)
            _configure_session_proxies(ks, proxy_url)
            ks.download(infos)
            for info in infos:
                path = getattr(info, "save_path", None)
                if path:
                    return str(path)
            return None
        client = _client()
        _configure_session_proxies(client, proxy_url)
        infos = client.parsefromurl(url)
        if not infos:
            return None
        client.download(infos)
        for info in infos:
            path = getattr(info, "save_path", None)
            if path:
                return str(path)
        return None


def _run_cli() -> None:
    payload = json.loads(sys.stdin.read() or "{}")
    action = payload.get("action")
    proxy_url = payload["proxy_url"]
    cookie_opts = CookieOpts(
        cookiefile=payload.get("cookiefile"),
        cookies_from_browser=payload.get("cookies_from_browser"),
    )
    engine = VideofetchEngine()
    try:
        with redirect_stdout(sys.stderr), cookie_scope(cookie_opts):
            if action == "extract":
                out = engine._extract_in_process(payload["url"], proxy_url=proxy_url)
            elif action == "download":
                path = engine._download_in_process(payload["url"], payload["dest_dir"], proxy_url=proxy_url)
                out = {"ok": True, "path": path}
            else:
                out = {"ok": False, "error": f"Unknown videofetch action: {action!r}"}
    except BaseException as exc:
        out = {"ok": False, "error": str(exc)[:240]}
        sys.stdout.write(json.dumps(out) + "\n")
        sys.stdout.flush()
        sys.exit(1)
    sys.stdout.write(json.dumps(out) + "\n")
    sys.stdout.flush()


if __name__ == "__main__":
    _run_cli()
