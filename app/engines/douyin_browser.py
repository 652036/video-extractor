"""Douyin headless Chrome engine (stage 15).

Reproduces a proven guest Chrome session:
  https://www.iesdouyin.com/share/video/{aweme_id}/  (trailing slash REQUIRED)
redirects to www.douyin.com/video/{id}; <video> plays muted behind a login QR.
We never click the login modal.

<video> src is an MSE blob. Real media is in network / Performance
(host like v5-dy-ov-experiment.zjcdn.com, mime_type=video_mp4) or in
mobile share-page SSR play_addr after Chrome passes the WAF challenge.

No user cookies, no VIP/DRM, no login.
"""

from __future__ import annotations

import asyncio
import logging
import os
import shutil
import threading
import time
from pathlib import Path
from urllib.parse import urlparse

import anyio

from ..config import MOBILE_UA, ROOT, UA
from ..network import (
    BlockedUrlError,
    configure_playwright_context_async,
    ensure_allowed_url,
    policy_async_client,
    policy_client,
)
from ..media_content import media_kind
from ..redaction import redact_exception, redact_url
from ..urls import aweme_id_of, is_douyin
from ..util import platform_of

log = logging.getLogger("video_extractor")

NAME = "douyin-browser"
STAGE = 15
TIMEOUT_S = 25.0
PROFILE_DIR = ROOT / ".pw-douyin"

CDN_HOSTS = ("zjcdn", "douyinvod", "bytecdn", "snssdk.com", "bytecdn.cn")
REJECT_HOSTS = ("douyinstatic.com", "byteimg.com", "douyinpic.com", "douyincdn.com")

RANGE_HEADERS = {
    "User-Agent": MOBILE_UA,
    "Referer": "https://www.douyin.com/",
    "Range": "bytes=0-2047",
    "Accept": "*/*",
}

CHROME_NO_SANDBOX_ENV = "VIDEO_EXTRACTOR_CHROME_NO_SANDBOX"

CHROME_ARGS = [
    "--disable-dev-shm-usage",
    "--autoplay-policy=no-user-gesture-required",
    "--mute-audio",
    "--disable-blink-features=AutomationControlled",
    "--disable-features=Translate,MediaRouter",
]

IPHONE_UA = (
    "Mozilla/5.0 (iPhone; CPU iPhone OS 17_2 like Mac OS X) "
    "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 "
    "Mobile/15E148 Safari/604.1"
)

_LOCK = threading.Lock()


def _share_url(url: str) -> str:
    aid = aweme_id_of(url)
    if aid:
        return f"https://www.iesdouyin.com/share/video/{aid}/"
    return url if url.endswith("/") else url + "/"


def _looks_video(url: str, content_type: str = "") -> bool:
    if not url or not url.startswith("http"):
        return False
    low = url.lower()
    if low.startswith(("blob:", "data:", "javascript:")):
        return False
    parsed = urlparse(url)
    host = (parsed.hostname or "").lower()
    if any(h in host for h in REJECT_HOSTS):
        return False
    path = (parsed.path or "").lower()
    if path.endswith((".js", ".css", ".png", ".jpg", ".jpeg", ".webp", ".gif", ".svg", ".woff", ".woff2", ".ico", ".json", ".html")):
        return False
    if "/aweme/v1/web/" in low or "/web/aweme/detail" in low:
        return False
    if "mime_type=video_mp4" in low or "mime_type=video_webm" in low:
        return True
    if any(h in host or h in low for h in CDN_HOSTS) and (
        "play" in low or "video" in low or "mime_type=" in low or "tos-cn-v-" in low
    ):
        if "/aweme/v1/play" in low or "tos-cn-v-" in low or any(
            h in host for h in ("zjcdn", "douyinvod", "bytecdn")
        ):
            return True
    if "/aweme/v1/play" in low:
        return True
    if "tos-cn-v-" in low and ("video" in low or ".mp4" in low):
        return True
    ct = (content_type or "").lower()
    if "video/mp4" in ct and any(h in host for h in ("zjcdn", "douyinvod", "bytecdn", "snssdk")):
        return True
    return False


def _rank(url: str) -> tuple:
    low = url.lower()
    watermarked = 1 if "playwm" in low else 0
    preferred = 0
    if "mime_type=video_mp4" in low:
        preferred -= 3
    if any(h in low for h in ("zjcdn", "tos-cn-v-", "douyinvod")):
        preferred -= 2
    if "/aweme/v1/play" in low and "playwm" not in low:
        preferred -= 1
    return (watermarked, preferred, len(url))


def _is_mp4(status: int, content_type: str, body: bytes) -> bool:
    return status in (200, 206) and media_kind(body or b"", content_type) in {"mp4", "webm"}


_BROWSER_PROBE_TTL = 30.0
_BROWSER_PROBE_LOCK = threading.Lock()
_BROWSER_PROBE_CACHE: tuple[tuple[str, ...], float, bool] | None = None


def clear_browser_installed_cache() -> None:
    """Clear the cached browser availability probe (intended for tests)."""
    global _BROWSER_PROBE_CACHE
    with _BROWSER_PROBE_LOCK:
        _BROWSER_PROBE_CACHE = None


def _browser_env_key() -> tuple[str, ...]:
    return (
        os.environ.get("PATH", ""),
        os.environ.get("PLAYWRIGHT_BROWSERS_PATH", ""),
        os.environ.get("LOCALAPPDATA", ""),
        os.environ.get("PROGRAMFILES", ""),
        os.environ.get("PROGRAMFILES(X86)", ""),
    )


def _probe_browser_installed() -> bool:
    if any(shutil.which(name) for name in ("google-chrome", "google-chrome-stable")):
        return True
    chrome_paths = [Path("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome")]
    for variable in ("PROGRAMFILES", "PROGRAMFILES(X86)", "LOCALAPPDATA"):
        if os.environ.get(variable):
            chrome_paths.append(Path(os.environ[variable]) / "Google/Chrome/Application/chrome.exe")
    if any(path.is_file() for path in chrome_paths):
        return True
    roots = [Path.home() / ".cache/ms-playwright", Path.home() / "Library/Caches/ms-playwright"]
    custom = os.environ.get("PLAYWRIGHT_BROWSERS_PATH")
    if custom and custom != "0":
        roots = [Path(custom)]
    if os.environ.get("LOCALAPPDATA"):
        roots.append(Path(os.environ["LOCALAPPDATA"]) / "ms-playwright")
    try:
        import playwright
        roots.append(Path(playwright.__file__).parent / "driver/package/.local-browsers")
    except (ImportError, TypeError):
        pass
    patterns = (
        "chromium-*/chrome-linux*/chrome", "chromium-*/chrome-win*/chrome.exe",
        "chromium-*/chrome-mac*/Chromium.app/Contents/MacOS/Chromium",
        "chromium_headless_shell-*/chrome-linux*/headless_shell",
        "chromium_headless_shell-*/chrome-headless-shell-linux*/chrome-headless-shell",
        "chromium_headless_shell-*/chrome-headless-shell-win*/chrome-headless-shell.exe",
    )
    return any(path.is_file() for root in roots for pattern in patterns for path in root.glob(pattern))


def _browser_installed() -> bool:
    """Do not advertise a usable browser just because the Python package imports."""
    global _BROWSER_PROBE_CACHE
    key = _browser_env_key()
    now = time.monotonic()
    with _BROWSER_PROBE_LOCK:
        cached = _BROWSER_PROBE_CACHE
        if cached is not None and cached[0] == key and (now - cached[1]) < _BROWSER_PROBE_TTL:
            return cached[2]
    installed = _probe_browser_installed()
    with _BROWSER_PROBE_LOCK:
        _BROWSER_PROBE_CACHE = (key, time.monotonic(), installed)
    return installed


_MAX_VERIFY_REDIRECTS = 5


def _verify_httpx(url: str, *, apply_cookies=None) -> bool:
    try:
        ensure_allowed_url(url)
        hooks = {"request": [apply_cookies]} if apply_cookies is not None else None
        with policy_client(
            follow_redirects=True, max_redirects=_MAX_VERIFY_REDIRECTS,
            timeout=8.0, headers=RANGE_HEADERS, event_hooks=hooks,
        ) as client:
            with client.stream("GET", url) as resp:
                buf = bytearray()
                for chunk in resp.iter_bytes(2048):
                    buf.extend(chunk)
                    if len(buf) >= 2048:
                        break
                status = resp.status_code
                ct = resp.headers.get("content-type") or ""
        ok = _is_mp4(status, ct, bytes(buf[:2048]))
        log.info(
            "douyin-browser range status=%s ct=%s host=%s ok=%s",
            status,
            ct[:32],
            urlparse(url).hostname,
            ok,
        )
        return ok
    except BlockedUrlError:
        raise
    except Exception as exc:
        log.info("douyin-browser range fail host=%s err=%s", urlparse(url).hostname, redact_exception(exc))
        return False


def _verify_page(page, url: str) -> bool:
    # Keep verification on the pinned transport even when it needs browser cookies.
    # Ask Playwright for only the cookies applicable to each particular redirect URL.
    def scoped_browser_cookies(request) -> None:
        ensure_allowed_url(str(request.url))
        request.headers.pop("Cookie", None)
        cookies = page.context.cookies([str(request.url)])
        if cookies:
            request.headers["Cookie"] = "; ".join(f"{row['name']}={row['value']}" for row in cookies)

    try:
        return _verify_httpx(url, apply_cookies=scoped_browser_cookies)
    except BlockedUrlError:
        return False


def _verify(url: str, page=None) -> bool:
    try:
        ensure_allowed_url(url)
        if _verify_httpx(url):
            return True
    except BlockedUrlError:
        return False
    if page is not None:
        return _verify_page(page, url)
    return False


async def _verify_httpx_async(url: str, *, apply_cookies=None) -> bool:
    try:
        await anyio.to_thread.run_sync(ensure_allowed_url, url)
        hooks = {"request": [apply_cookies]} if apply_cookies is not None else None
        async with policy_async_client(
            follow_redirects=True, max_redirects=_MAX_VERIFY_REDIRECTS,
            timeout=8.0, headers=RANGE_HEADERS, event_hooks=hooks,
        ) as client:
            async with client.stream("GET", url) as resp:
                buf = bytearray()
                async for chunk in resp.aiter_bytes(2048):
                    buf.extend(chunk)
                    if len(buf) >= 2048:
                        break
                status = resp.status_code
                ct = resp.headers.get("content-type") or ""
        ok = _is_mp4(status, ct, bytes(buf[:2048]))
        log.info(
            "douyin-browser range status=%s ct=%s host=%s ok=%s",
            status,
            ct[:32],
            urlparse(url).hostname,
            ok,
        )
        return ok
    except BlockedUrlError:
        raise
    except Exception as exc:
        log.info("douyin-browser range fail host=%s err=%s", urlparse(url).hostname, redact_exception(exc))
        return False


async def _verify_page_async(page, url: str) -> bool:
    # Keep verification on the pinned transport even when it needs browser cookies.
    # Ask Playwright for only the cookies applicable to each particular redirect URL.
    async def scoped_browser_cookies(request) -> None:
        await anyio.to_thread.run_sync(ensure_allowed_url, str(request.url))
        request.headers.pop("Cookie", None)
        cookies = await page.context.cookies([str(request.url)])
        if cookies:
            request.headers["Cookie"] = "; ".join(f"{row['name']}={row['value']}" for row in cookies)

    try:
        return await _verify_httpx_async(url, apply_cookies=scoped_browser_cookies)
    except BlockedUrlError:
        return False


async def _verify_async(url: str, page=None) -> bool:
    try:
        await anyio.to_thread.run_sync(ensure_allowed_url, url)
        if await _verify_httpx_async(url):
            return True
    except BlockedUrlError:
        return False
    if page is not None:
        return await _verify_page_async(page, url)
    return False


async def _collect_perf_async(page) -> list[str]:
    try:
        names = await page.evaluate(
            """() => performance.getEntriesByType('resource').map(e => e.name || '')"""
        )
    except Exception:
        return []
    return [n for n in (names or []) if isinstance(n, str) and _looks_video(n)]


async def _nudge_play_async(page) -> None:
    try:
        await page.evaluate(
            """() => {
                document.querySelectorAll('video').forEach(v => {
                    try {
                        v.muted = true;
                        v.defaultMuted = true;
                        v.volume = 0;
                        const p = v.play();
                        if (p && p.catch) p.catch(() => {});
                    } catch (e) {}
                });
            }"""
        )
    except Exception:
        pass


async def _harvest_html_play_async(page) -> tuple[list[str], str | None, str | None]:
    try:
        html = await page.content() or ""
    except Exception:
        return [], None, None
    try:
        from .sharepage import _dewatermark, _parse_douyin_html

        parsed = _parse_douyin_html(page.url or "", html)
    except Exception:
        return [], None, None
    if not parsed:
        return [], None, None
    title = parsed.get("title")
    thumb = parsed.get("thumbnail")
    direct = parsed.get("direct_url")
    if not direct:
        return [], title, thumb
    direct = _dewatermark(direct)
    return [direct], title, thumb


async def _title_of_async(page) -> str:
    try:
        title = await page.evaluate(
            """() => {
                const og = document.querySelector('meta[property="og:title"]');
                if (og && og.content) return og.content;
                return document.title || '';
            }"""
        )
    except Exception:
        title = ""
    title = (title or "").strip()
    for suffix in (" - 抖音", " - Douyin", "_抖音"):
        if title.endswith(suffix):
            title = title[: -len(suffix)].strip()
    return title or "douyin"


def _collect_perf(page) -> list[str]:
    try:
        names = page.evaluate(
            """() => performance.getEntriesByType('resource').map(e => e.name || '')"""
        )
    except Exception:
        return []
    return [n for n in (names or []) if isinstance(n, str) and _looks_video(n)]


def _nudge_play(page) -> None:
    try:
        page.evaluate(
            """() => {
                document.querySelectorAll('video').forEach(v => {
                    try {
                        v.muted = true;
                        v.defaultMuted = true;
                        v.volume = 0;
                        const p = v.play();
                        if (p && p.catch) p.catch(() => {});
                    } catch (e) {}
                });
            }"""
        )
    except Exception:
        pass


def _harvest_html_play(page) -> tuple[list[str], str | None, str | None]:
    try:
        html = page.content() or ""
    except Exception:
        return [], None, None
    try:
        from .sharepage import _dewatermark, _parse_douyin_html

        parsed = _parse_douyin_html(page.url or "", html)
    except Exception:
        return [], None, None
    if not parsed:
        return [], None, None
    title = parsed.get("title")
    thumb = parsed.get("thumbnail")
    direct = parsed.get("direct_url")
    if not direct:
        return [], title, thumb
    direct = _dewatermark(direct)
    return [direct], title, thumb


def _title_of(page) -> str:
    try:
        title = page.evaluate(
            """() => {
                const og = document.querySelector('meta[property="og:title"]');
                if (og && og.content) return og.content;
                return document.title || '';
            }"""
        )
    except Exception:
        title = ""
    title = (title or "").strip()
    for suffix in (" - 抖音", " - Douyin", "_抖音"):
        if title.endswith(suffix):
            title = title[: -len(suffix)].strip()
    return title or "douyin"


def _ok(url: str, *, title: str, direct: str, page: str, thumb: str | None = None) -> dict:
    return {
        "ok": True,
        "title": title or "douyin",
        "ext": "mp4",
        "filesize": None,
        "thumbnail": thumb if isinstance(thumb, str) else None,
        "extractor": NAME,
        "extractor_key": "DouyinBrowser",
        "platform": platform_of(url, "Douyin"),
        "direct_url": direct,
        "needs_merge": False,
        "page_url": page or url,
    }


class DouyinBrowserEngine:
    name = NAME
    stage = STAGE

    def available(self) -> bool:
        try:
            from playwright.async_api import async_playwright  # noqa: F401
        except Exception:
            return False
        return _browser_installed()

    def version(self) -> str:
        try:
            from importlib.metadata import version

            return f"playwright-{version('playwright')}"
        except Exception:
            return "playwright+chrome"

    def matches(self, url: str) -> bool:
        return is_douyin(url)

    def extract(self, url: str) -> dict:
        if not is_douyin(url):
            return {"ok": False, "error": "douyin-browser 仅处理抖音"}
        if not _LOCK.acquire(blocking=False):
            return {"ok": False, "error": "douyin-browser 正忙，请稍后重试", "busy": True}
        try:
            return _extract_locked(url)
        finally:
            _LOCK.release()


def _chrome_no_sandbox_enabled() -> bool:
    return (os.environ.get(CHROME_NO_SANDBOX_ENV) or "").strip().lower() in {"1", "true", "yes", "on"}


def _chrome_launch_args() -> list[str]:
    args = list(CHROME_ARGS)
    if _chrome_no_sandbox_enabled():
        args.append("--no-sandbox")
    return args


def _launch_browser(p):
    no_sandbox = _chrome_no_sandbox_enabled()
    args = _chrome_launch_args()
    sandbox = not no_sandbox
    try:
        return p.chromium.launch(channel="chrome", headless=True, args=args, chromium_sandbox=sandbox)
    except Exception as exc:
        log.info("douyin-browser chrome channel failed: %s; trying bundled chromium", redact_exception(exc))
        try:
            return p.chromium.launch(headless=True, args=args, chromium_sandbox=sandbox)
        except Exception as fallback_exc:
            if not no_sandbox:
                log.warning(
                    "Chromium sandboxed launch failed (%s). If running in an unprivileged container "
                    "without user namespaces or setuid sandbox support, set %s=1 to explicitly opt in "
                    "to --no-sandbox.",
                    redact_exception(fallback_exc),
                    CHROME_NO_SANDBOX_ENV,
                )
            raise


async def _launch_browser_async(p):
    no_sandbox = _chrome_no_sandbox_enabled()
    args = _chrome_launch_args()
    sandbox = not no_sandbox
    try:
        return await p.chromium.launch(channel="chrome", headless=True, args=args, chromium_sandbox=sandbox)
    except Exception as exc:
        log.info("douyin-browser chrome channel failed: %s; trying bundled chromium", redact_exception(exc))
        try:
            return await p.chromium.launch(headless=True, args=args, chromium_sandbox=sandbox)
        except Exception as fallback_exc:
            if not no_sandbox:
                log.warning(
                    "Chromium sandboxed launch failed (%s). If running in an unprivileged container "
                    "without user namespaces or setuid sandbox support, set %s=1 to explicitly opt in "
                    "to --no-sandbox.",
                    redact_exception(fallback_exc),
                    CHROME_NO_SANDBOX_ENV,
                )
            raise


def _extract_locked(url: str) -> dict:
    return asyncio.run(_extract_locked_async(url))


async def _extract_locked_async(url: str) -> dict:
    from playwright.async_api import async_playwright

    aid = aweme_id_of(url)
    target = _share_url(url)
    candidates: list[str] = []
    seen: set[str] = set()
    failed_verify: set[str] = set()
    title = "douyin"
    thumb: str | None = None
    page_url = target
    deadline = time.monotonic() + TIMEOUT_S

    def add(u: str, content_type: str = "") -> None:
        if not u or u in seen:
            return
        if not _looks_video(u, content_type):
            return
        try:
            ensure_allowed_url(u)
        except BlockedUrlError:
            return
        seen.add(u)
        candidates.append(u)
        log.info("douyin-browser candidate host=%s", urlparse(u).hostname)

    def attach(page):
        def on_request(req):
            try:
                add(req.url)
            except Exception:
                pass

        def on_response(resp):
            try:
                ct = ""
                try:
                    ct = resp.headers.get("content-type") or ""
                except Exception:
                    ct = ""
                add(resp.url, ct)
            except Exception:
                pass

        page.on("request", on_request)
        page.on("response", on_response)

    async def try_candidates(page) -> dict | None:
        nonlocal title
        for cand in sorted(candidates, key=_rank):
            if cand in failed_verify:
                continue
            if await _verify_async(cand, page):
                title = title if title and title != "douyin" else await _title_of_async(page)
                log.info("douyin-browser ok host=%s title=%s", urlparse(cand).hostname, (title or "")[:40])
                return _ok(url, title=title, direct=cand, page=page.url or page_url, thumb=thumb)
            failed_verify.add(cand)
        return None

    async def check_html(page) -> dict | None:
        nonlocal title, thumb
        extras, html_title, html_thumb = await _harvest_html_play_async(page)
        if html_title:
            title = html_title
        if html_thumb:
            thumb = html_thumb
        for extra in extras:
            try:
                await anyio.to_thread.run_sync(ensure_allowed_url, extra)
            except BlockedUrlError:
                failed_verify.add(extra)
                continue
            add(extra)
            if extra not in failed_verify and await _verify_async(extra, page):
                log.info("douyin-browser html-play ok host=%s", urlparse(extra).hostname)
                return _ok(url, title=title, direct=extra, page=page.url or page_url, thumb=thumb)
            failed_verify.add(extra)
        return None

    last_err = "未捕获到视频地址"
    try:
        async with async_playwright() as p:
            browser = await _launch_browser_async(p)
            try:
                # 1) Mobile share flow first: www.douyin.com/video/{id} passes WAF and redirects
                # to m.douyin.com/share/video/{id} whose SSR HTML immediately embeds play_addr.
                mobile = await browser.new_context(
                    locale="zh-CN",
                    timezone_id="Asia/Shanghai",
                    viewport={"width": 390, "height": 844},
                    user_agent=IPHONE_UA,
                    is_mobile=True,
                    has_touch=True,
                    service_workers="block",
                    extra_http_headers={"Accept-Language": "zh-CN,zh;q=0.9"},
                )
                close_mobile_routes = None
                try:
                    close_mobile_routes = await configure_playwright_context_async(mobile)
                    await mobile.add_init_script(
                        "Object.defineProperty(navigator, 'webdriver', {get: () => undefined});"
                    )
                    mpage = await mobile.new_page()
                    attach(mpage)
                    mobile_targets = []
                    if aid:
                        mobile_targets.append(f"https://www.douyin.com/video/{aid}")
                    mobile_targets.append(target)
                    for mt in mobile_targets:
                        if time.monotonic() >= deadline - 1.5:
                            break
                        try:
                            await mpage.goto(
                                mt,
                                wait_until="domcontentloaded",
                                timeout=int(max(3.0, min(10.0, deadline - time.monotonic())) * 1000),
                            )
                        except Exception as exc:
                            log.info(
                                "douyin-browser mobile goto fail %s: %s",
                                redact_url(mt),
                                redact_exception(exc),
                            )
                            continue
                        page_url = mpage.url or page_url
                        reloaded_share = False
                        mobile_until = min(deadline, time.monotonic() + 5.0)
                        while time.monotonic() < mobile_until:
                            t = await _title_of_async(mpage)
                            if t and t != "douyin":
                                title = t
                            hit = await check_html(mpage)
                            if hit:
                                return hit
                            if (
                                not reloaded_share
                                and "/share/" in (mpage.url or "")
                                and (deadline - time.monotonic()) > 2.5
                            ):
                                try:
                                    has_router_only = await mpage.evaluate(
                                        """() => {
                                            const rd = window._ROUTER_DATA && window._ROUTER_DATA.loaderData;
                                            if (!rd) return false;
                                            return JSON.stringify(rd).indexOf('videoInfoRes') === -1;
                                        }"""
                                    )
                                except Exception:
                                    has_router_only = False
                                if has_router_only:
                                    reloaded_share = True
                                    try:
                                        await mpage.reload(
                                            wait_until="domcontentloaded",
                                            timeout=int(max(3.0, min(8.0, deadline - time.monotonic())) * 1000),
                                        )
                                        mobile_until = min(deadline, time.monotonic() + 4.0)
                                        continue
                                    except Exception:
                                        pass
                            for name in await _collect_perf_async(mpage):
                                add(name)
                            hit = await try_candidates(mpage)
                            if hit:
                                return hit
                            await mpage.wait_for_timeout(250)
                finally:
                    try:
                        await mobile.close()
                    finally:
                        if close_mobile_routes is not None:
                            await close_mobile_routes()

                # 2) Desktop fallback: iesdouyin trailing-slash -> www.douyin.com/video.
                if time.monotonic() < deadline - 2.0:
                    desktop = await browser.new_context(
                        locale="zh-CN",
                        timezone_id="Asia/Shanghai",
                        viewport={"width": 1280, "height": 800},
                        user_agent=UA,
                        service_workers="block",
                        extra_http_headers={"Accept-Language": "zh-CN,zh;q=0.9"},
                    )
                    close_desktop_routes = None
                    try:
                        close_desktop_routes = await configure_playwright_context_async(desktop)
                        await desktop.add_init_script(
                            "Object.defineProperty(navigator, 'webdriver', {get: () => undefined});"
                        )
                        dpage = await desktop.new_page()
                        attach(dpage)
                        remain_ms = int(max(3.0, min(10.0, deadline - time.monotonic())) * 1000)
                        await dpage.goto(target, wait_until="domcontentloaded", timeout=remain_ms)
                        try:
                            await dpage.wait_for_url("**/*douyin.com/video/**", timeout=4000)
                        except Exception:
                            pass
                        page_url = dpage.url or target
                        t = await _title_of_async(dpage)
                        if t and t != "douyin":
                            title = t
                        # Login QR may appear. Do not click, dismiss, or fill it.
                        desktop_until = min(deadline, time.monotonic() + 6.0)
                        while time.monotonic() < desktop_until:
                            await _nudge_play_async(dpage)
                            for name in await _collect_perf_async(dpage):
                                add(name)
                            hit = await check_html(dpage)
                            if hit:
                                return hit
                            hit = await try_candidates(dpage)
                            if hit:
                                return hit
                            await dpage.wait_for_timeout(300)
                    finally:
                        try:
                            await desktop.close()
                        finally:
                            if close_desktop_routes is not None:
                                await close_desktop_routes()
                last_err = f"超时未拿到可播放地址（候选 {len(candidates)}）"
            finally:
                await browser.close()
    except Exception as exc:
        last_err = redact_exception(exc)
        log.info("douyin-browser fail: %s", last_err)

    for cand in sorted(candidates, key=_rank):
        if cand in failed_verify:
            continue
        if await _verify_async(cand):
            return _ok(url, title=title, direct=cand, page=page_url, thumb=thumb)
    return {"ok": False, "error": last_err}
