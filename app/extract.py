"""URL parse + staged multi-engine race. First success wins; others cancelled."""

from __future__ import annotations

import asyncio
import logging
import threading
import time

import anyio

from .config import BROWSER_TIMEOUT, CN_OVERALL_TIMEOUT, ENGINE_TIMEOUT, OVERALL_TIMEOUT, SHARE_TIMEOUT
from .cookies import current
from .engines import load_engines
from .network import async_blocked_result_url
from .redaction import redact_exception, redact_text
from .resources import BROWSER_ADMISSION, EXTRACT_PROCESS_WORK, ResourceBusy
from .urls import (
    aweme_id_of, canonical_media_url, expand_share_url, is_cn_short_video,
    is_douyin, is_kuaishou, is_share_url, is_xianyu, photo_id_of,
    xianyu_item_id_of, ytdlp_url,
)
from .util import extract_url, hostname_of, is_blocked, is_public_platform_url, platform_of

log = logging.getLogger("video_extractor")

_ENGINES = None
_ENGINES_LOCK = threading.Lock()
_OPAQUE_EGRESS_ENGINES = {"yt-dlp", "videofetch", "you-get", "lux", "webparser"}
_RESOLVING_ENGINES = {"share-page", "douyin-browser", "xianyu"}

SHARE_STAGE = 10
BROWSER_STAGE = 15
CORE_STAGE = 20
FALLBACK_STAGE = 30
WEBPARSER_MIN_S = 15.0
BROWSER_MIN_S = BROWSER_TIMEOUT


def get_engines():
    global _ENGINES
    if _ENGINES is None:
        with _ENGINES_LOCK:
            if _ENGINES is None:
                _ENGINES = load_engines()
    return _ENGINES


def engines_status() -> list[dict]:
    out = []
    for e in get_engines():
        try:
            avail = bool(e.available())
            ver = e.version() if avail else None
        except Exception:
            avail, ver = False, None
        out.append({"name": e.name, "available": avail, "version": ver})
    return out


def normalize_input(text: str) -> tuple[str | None, str | None]:
    url = extract_url(text or "")
    if not url:
        return None, "未找到有效链接，请粘贴含 http(s) 的分享口令或网址"
    blocked = is_blocked(url)
    if blocked:
        return None, f"不支持会员/DRM 平台：{blocked}"
    return url, None


def _stage_of(engine) -> int:
    return int(getattr(engine, "stage", CORE_STAGE))


def _is_available(engine) -> bool:
    try:
        return bool(engine.available())
    except Exception as exc:
        log.warning("engine %s availability check failed: %s", getattr(engine, "name", "unknown"), redact_exception(exc))
        return False


def _matches(engine, url: str) -> bool:
    fn = getattr(engine, "matches", None)
    if fn is None:
        # Opaque third-party engines cannot expose a per-redirect policy hook, so arbitrary
        # redirectors must not cross into them.
        return is_public_platform_url(url)
    try:
        return bool(fn(url))
    except Exception:
        return False


def _has_engine(group: list, name: str) -> bool:
    return any(getattr(e, "name", "") == name for e in group)


def _extract_in_worker(engine, url: str) -> dict:
    from .media_validation import validate_result

    return validate_result(engine.extract(url))


async def _expand_share(url: str) -> str:
    if not is_share_url(canonical_media_url(url)):
        return expand_share_url(url)
    return await EXTRACT_PROCESS_WORK.run(expand_share_url, url, timeout=12.0)


async def _run_engine(engine, url: str, timeout: float) -> dict:
    extract_async = getattr(engine, "extract_async", None)
    if callable(extract_async):
        async def _run_async() -> dict:
            result = await extract_async(url)
            if isinstance(result, dict) and result.get("ok") and result.get("_media_checked") is not True:
                from .media_validation import validate_result_async

                result = await validate_result_async(result)
            return result

        try:
            return await asyncio.wait_for(_run_async(), timeout=timeout)
        except ResourceBusy:
            return {"ok": False, "error": "服务繁忙，请稍后重试", "busy": True}

    browser_lease = None
    lease_handed_off = False
    try:
        if getattr(engine, "name", "") in {"douyin-browser", "xianyu"}:
            browser_lease = BROWSER_ADMISSION.try_acquire()
            if browser_lease is None:
                raise ResourceBusy("浏览器解析正忙，请稍后重试")
        run_kwargs = {"timeout": timeout, "cookie_opts": current()}
        if browser_lease is not None:
            run_kwargs["on_release"] = browser_lease.release
            lease_handed_off = True
        return await EXTRACT_PROCESS_WORK.run(
            _extract_in_worker,
            engine,
            url,
            **run_kwargs,
        )
    except ResourceBusy:
        return {"ok": False, "error": "服务繁忙，请稍后重试", "busy": True}
    finally:
        if browser_lease is not None and not lease_handed_off:
            browser_lease.release()


async def _race(
    engines: list, url: str, deadline: float, per_timeout: float,
    resolved_urls: list[str] | None = None,
) -> tuple[dict | None, list[str], bool]:
    errors: list[str] = []
    needs_cookie = False
    if not engines:
        return None, errors, needs_cookie

    async def run(engine):
        remain = min(per_timeout, max(0.5, deadline - time.monotonic()))
        return await _run_engine(engine, url, remain)

    tasks: dict[asyncio.Task, str] = {}
    for engine in engines:
        tasks[asyncio.create_task(run(engine), name=engine.name)] = engine.name

    winner = None
    try:
        pending: set[asyncio.Task] = set(tasks)
        while pending:
            remain = deadline - time.monotonic()
            if remain <= 0:
                errors.append("整体超时")
                break
            done, pending = await asyncio.wait(pending, timeout=remain, return_when=asyncio.FIRST_COMPLETED)
            if not done:
                errors.append("整体超时")
                break
            for task in done:
                name = tasks.get(task, task.get_name())
                try:
                    result = task.result()
                except asyncio.TimeoutError:
                    errors.append(f"{name}: 超时")
                    continue
                except asyncio.CancelledError:
                    continue
                except Exception as exc:
                    errors.append(f"{name}: {redact_exception(exc)}")
                    continue
                if not isinstance(result, dict):
                    if result is None:
                        errors.append(f"{name}: 失败")
                    else:
                        errors.append(f"{name}: 返回格式异常 ({type(result).__name__})")
                    continue
                if result and result.get("blocked"):
                    winner = result
                    for p in pending:
                        p.cancel()
                    pending.clear()
                    break
                if result and resolved_urls is not None and name in _RESOLVING_ENGINES:
                    discovered = result.get("resolved_url")
                    if (isinstance(discovered, str) and len(discovered) <= 8192
                            and discovered not in resolved_urls):
                        resolved_urls.append(discovered)
                if result and result.get("ok"):
                    if result.get("_url_policy_checked") is not True:
                        violation = await async_blocked_result_url(result)
                        if violation:
                            field, blocked = violation
                            winner = {
                                "ok": False,
                                "blocked": True,
                                "error": f"不支持会员/DRM 平台：{blocked}（{field}）",
                            }
                            for p in pending:
                                p.cancel()
                            pending.clear()
                            break
                    winner = dict(result)
                    winner["_url_policy_checked"] = True
                    for p in pending:
                        p.cancel()
                    pending.clear()
                    break
                if result and result.get("needs_cookie"):
                    needs_cookie = True
                    errors.append(f"{name}: {redact_text(result.get('error') or '解析器提示需要登录', max_len=160)}")
                else:
                    errors.append(f"{name}: {redact_text((result or {}).get('error') or '失败', max_len=160)}")
            if winner:
                break
    finally:
        for task in tasks:
            if not task.done():
                task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)
    return winner, errors, needs_cookie


def _usable_resolution(original: str, resolved: str, candidate: str) -> bool:
    """A built-in resolver may reveal the same requested site's content URL."""
    if not is_public_platform_url(candidate) or not is_public_platform_url(ytdlp_url(original, candidate)):
        return False
    for predicate, identify in (
        (is_douyin, aweme_id_of), (is_kuaishou, photo_id_of), (is_xianyu, xianyu_item_id_of),
    ):
        if predicate(original) or predicate(resolved):
            if not predicate(candidate):
                return False
            wanted_id = identify(resolved) or identify(original)
            return not wanted_id or wanted_id == identify(candidate)
    return False


def _available_engines() -> list:
    return [e for e in get_engines() if _is_available(e)]


async def extract_media(url: str) -> dict:
    engines = await anyio.to_thread.run_sync(_available_engines)
    if not engines:
        return {"ok": False, "error": "没有可用的解析引擎"}

    host = hostname_of(url)
    errors: list[str] = []
    needs_cookie = False

    resolved = url
    try:
        resolved = await _expand_share(url)
    except ResourceBusy:
        return {"ok": False, "error": "服务繁忙，请稍后重试", "busy": True}
    except Exception as exc:
        errors.append(f"短链展开: {redact_exception(exc)}")
        resolved = url

    blocked = is_blocked(resolved)
    if blocked:
        return {"ok": False, "error": f"不支持会员/DRM 平台：{blocked}"}

    cn = is_cn_short_video(url) or is_cn_short_video(resolved)
    douyin = is_douyin(url) or is_douyin(resolved)
    overall = CN_OVERALL_TIMEOUT if cn else OVERALL_TIMEOUT
    deadline = time.monotonic() + overall

    race_url = ytdlp_url(url, resolved)
    blocked = is_blocked(race_url)
    if blocked:
        return {"ok": False, "blocked": True, "error": f"不支持会员/DRM 平台：{blocked}"}

    def matches_any(engine) -> bool:
        if getattr(engine, "name", "") in _OPAQUE_EGRESS_ENGINES:
            return is_public_platform_url(race_url) and _matches(engine, race_url)
        if getattr(engine, "matches", None) is None:
            return _matches(engine, race_url)
        return _matches(engine, url) or (resolved != url and _matches(engine, resolved))

    named_fallback = {"webparser", "lux"}
    named_share = {"share-page"}
    named_browser = {"douyin-browser", "xianyu"}
    def classify_engines() -> tuple[list, list, list, list]:
        share = [e for e in engines if (e.name in named_share or _stage_of(e) <= SHARE_STAGE) and matches_any(e)]
        share_set = set(share)
        browser = [
            e for e in engines
            if e not in share_set and (e.name in named_browser or _stage_of(e) == BROWSER_STAGE) and matches_any(e)
        ]
        early_assigned = share_set | set(browser)
        fallback = [
            e for e in engines
            if e not in early_assigned and (e.name in named_fallback or _stage_of(e) >= FALLBACK_STAGE) and matches_any(e)
        ]
        assigned = early_assigned | set(fallback)
        core = [e for e in engines if e not in assigned and matches_any(e)]
        return share, browser, fallback, core

    attempted: set[str] = set()
    discovered_urls: list[str] = []

    def make_stages(share: list, browser: list, fallback: list, core: list) -> list[tuple[list, str, float, str]]:
        stages: list[tuple[list, str, float, str]] = []

        def add(group: list, target: str, per: float, label: str) -> None:
            remaining = [e for e in group if e.name not in attempted]
            if remaining:
                stages.append((remaining, target, per, label))

        # Douyin/Kuaishou: race share-page + public parsers + Chrome guest fetch
        # first, so yt-dlp's login hint cannot consume their budget.
        first = list(share)
        if cn:
            first.extend(e for e in fallback if e not in first)
            first = [e for e in browser if e not in first] + first
        first_remaining = [e for e in first if e.name not in attempted]
        first_budget = SHARE_TIMEOUT
        if _has_engine(first_remaining, "webparser"):
            first_budget = max(first_budget, WEBPARSER_MIN_S + 1.0)
        if _has_engine(first_remaining, "douyin-browser"):
            first_budget = max(first_budget, BROWSER_MIN_S)
        if first_remaining:
            add(first_remaining, resolved, first_budget, "first")
        if browser and not (cn and _has_engine(first, "douyin-browser")):
            add(browser, resolved, BROWSER_MIN_S, "browser")
        xianyu_only = (is_xianyu(url) or is_xianyu(resolved)) and _has_engine(browser, "xianyu")
        if not xianyu_only:
            add(core, race_url, ENGINE_TIMEOUT, "core")
            # A supported non-CN URL also deserves the remaining fallback budget.
            add(fallback, race_url, WEBPARSER_MIN_S + 1.0, "fallback")
        return stages

    webparser_budget = 0.0
    browser_budget = 0.0

    async def run_group(group: list, target: str, per: float) -> dict | None:
        nonlocal deadline, needs_cookie, webparser_budget, browser_budget
        has_wp = _has_engine(group, "webparser")
        has_br = _has_engine(group, "douyin-browser")
        remain = deadline - time.monotonic()
        extra_ok = (cn and has_wp and webparser_budget < WEBPARSER_MIN_S) or (
            has_br and browser_budget < BROWSER_MIN_S
        )
        if remain <= 0 and not extra_ok:
            return None
        if has_wp and remain < WEBPARSER_MIN_S:
            deadline = time.monotonic() + WEBPARSER_MIN_S + 1.0
            remain = deadline - time.monotonic()
            log.info("parse host=%s extend deadline so webparser gets %.0fs", host, WEBPARSER_MIN_S)
        if has_br and remain < BROWSER_MIN_S:
            deadline = time.monotonic() + BROWSER_MIN_S + 1.0
            remain = deadline - time.monotonic()
            log.info("parse host=%s extend deadline so douyin-browser gets %.0fs", host, BROWSER_MIN_S)
        if has_wp:
            webparser_budget = max(webparser_budget, min(per, max(remain, 0.0)))
        if has_br:
            browser_budget = max(browser_budget, min(per, max(remain, 0.0)))
        winner, stage_errors, stage_cookie = await _race(group, target, deadline, per, discovered_urls)
        errors.extend(stage_errors)
        needs_cookie = needs_cookie or stage_cookie
        return winner

    while True:
        # Re-evaluate after each failed stage: a share-page/browser engine can
        # resolve a short URL that the initial expansion could not resolve.
        share, browser, fallback, core = classify_engines()
        stages = make_stages(share, browser, fallback, core)
        if not stages:
            break
        group, target, per, label = stages[0]
        attempted.update(e.name for e in group)
        winner = await run_group(group, target, per)
        if winner:
            log.info("parse host=%s engine=%s stage=%s ok", host, winner.get("extractor"), label)
            return winner
        for discovered in discovered_urls:
            blocked = is_blocked(discovered)
            if blocked:
                return {"ok": False, "blocked": True, "error": f"不支持会员/DRM 平台：{blocked}"}
            candidate = canonical_media_url(discovered)
            if _usable_resolution(url, resolved, candidate):
                resolved = candidate
                race_url = ytdlp_url(url, candidate)
                break
        discovered_urls.clear()

    has_wp_engine = _has_engine(fallback, "webparser")
    wp_ready = (not cn) or (not has_wp_engine) or (webparser_budget >= WEBPARSER_MIN_S)
    br_ready = (not douyin) or (not browser) or (browser_budget >= BROWSER_MIN_S)

    if needs_cookie and wp_ready and br_ready:
        log.info(
            "parse host=%s needs_cookie cn=%s webparser_budget=%.1fs browser_budget=%.1fs",
            host,
            cn,
            webparser_budget,
            browser_budget,
        )
        detail = "；".join(errors[:8]) if errors else "needs cookie"
        hint = (
            "分享页/公共解析仍失败。可选最后手段：本机 Netscape cookies.txt "
            "或 VIDEO_EXTRACTOR_COOKIES / VIDEO_EXTRACTOR_COOKIES_FROM_BROWSER。"
            "不要把 Cookie 发给任何人。"
            if cn
            else "解析器提示可能需要登录；也可能是平台验证或解析器兼容性问题。可展开「本机 Cookies」上传 Netscape cookies.txt "
            "或使用 VIDEO_EXTRACTOR_COOKIES / VIDEO_EXTRACTOR_COOKIES_FROM_BROWSER。"
            "不要把 Cookie 发给任何人。"
        )
        return {
            "ok": False,
            "error": redact_text(detail, max_len=400),
            "needs_cookie": True,
            "platform": platform_of(resolved),
            "hint": hint,
        }

    if any("服务繁忙" in error or "正忙" in error for error in errors):
        return {"ok": False, "error": "服务繁忙，请稍后重试", "busy": True}

    log.info("parse host=%s fail webparser_budget=%.1fs", host, webparser_budget)
    detail = "；".join(errors[:8]) if errors else (
        "分享短链未能展开，请重试或粘贴平台内的视频详情页链接"
        if is_share_url(resolved) else "所有引擎均未能解析"
    )
    return {"ok": False, "error": redact_text(detail, max_len=400), "platform": platform_of(resolved)}
