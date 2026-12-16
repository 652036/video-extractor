"""Check candidates inside the existing killable extraction worker, before accepting a winner."""

from __future__ import annotations

import time
from urllib.parse import urlsplit

import httpx

from .cookies import current, httpx_cookie_jar
from .media_content import media_kind
from .network import BlockedUrlError, async_blocked_result_url, blocked_result_url, policy_async_client, policy_client

PROBE_BYTES = 4096
PROBE_SECONDS = 8.0


def _probe(url: str, page_url: str | None, headers: dict | None) -> dict:
    # Use the same request headers and scoped cookie policy as the actual download.
    from .download import _dl_headers

    parsed = urlsplit(url)
    if parsed.scheme not in {"http", "https"} or not parsed.hostname:
        return {"error": "候选地址不是有效的 HTTP(S) 媒体地址"}
    request_headers = _dl_headers(url, page_url, extra_headers=headers)
    request_headers.update({"Range": f"bytes=0-{PROBE_BYTES - 1}", "Accept-Encoding": "identity"})
    cookies = httpx.Cookies(httpx_cookie_jar())

    def apply_cookie_scope(request: httpx.Request) -> None:
        request.headers.pop("Cookie", None)
        cookies.set_cookie_header(request)

    deadline = time.monotonic() + PROBE_SECONDS
    with policy_client(
        follow_redirects=True,
        timeout=httpx.Timeout(PROBE_SECONDS, connect=4.0),
        max_redirects=5,
        headers=request_headers,
        cookies=cookies.jar,
        event_hooks={"request": [apply_cookie_scope]},
    ) as client:
        with client.stream("GET", url) as response:
            if response.status_code not in {200, 206}:
                return {"error": f"候选媒体地址返回 HTTP {response.status_code}", "http_status": response.status_code}
            if response.status_code == 206 and not response.headers.get("content-range", "").startswith("bytes 0-"):
                return {"error": "候选媒体返回了错误的分段范围"}
            prefix = bytearray()
            for chunk in response.iter_bytes(chunk_size=1024):
                if time.monotonic() > deadline:
                    return {"error": "候选媒体读取超时"}
                prefix.extend(chunk[: PROBE_BYTES - len(prefix)])
                if len(prefix) >= PROBE_BYTES:
                    break
            kind = media_kind(bytes(prefix), response.headers.get("content-type", ""))
            if not kind:
                return {"error": "候选地址未返回可识别的视频内容（可能是网页、错误响应或失效地址）"}
            return {"kind": kind, "http_status": response.status_code}


async def _probe_async(url: str, page_url: str | None, headers: dict | None) -> dict:
    # Use the same request headers, outbound URL policy, and scoped cookie policy as _probe.
    from .download import _dl_headers

    parsed = urlsplit(url)
    if parsed.scheme not in {"http", "https"} or not parsed.hostname:
        return {"error": "候选地址不是有效的 HTTP(S) 媒体地址"}
    request_headers = _dl_headers(url, page_url, extra_headers=headers)
    request_headers.update({"Range": f"bytes=0-{PROBE_BYTES - 1}", "Accept-Encoding": "identity"})
    cookies = httpx.Cookies(httpx_cookie_jar())

    async def apply_cookie_scope(request: httpx.Request) -> None:
        request.headers.pop("Cookie", None)
        cookies.set_cookie_header(request)

    deadline = time.monotonic() + PROBE_SECONDS
    async with policy_async_client(
        follow_redirects=True,
        timeout=httpx.Timeout(PROBE_SECONDS, connect=4.0),
        max_redirects=5,
        headers=request_headers,
        cookies=cookies.jar,
        event_hooks={"request": [apply_cookie_scope]},
    ) as client:
        async with client.stream("GET", url) as response:
            if response.status_code not in {200, 206}:
                return {"error": f"候选媒体地址返回 HTTP {response.status_code}", "http_status": response.status_code}
            if response.status_code == 206 and not response.headers.get("content-range", "").startswith("bytes 0-"):
                return {"error": "候选媒体返回了错误的分段范围"}
            prefix = bytearray()
            async for chunk in response.aiter_bytes(chunk_size=1024):
                if time.monotonic() > deadline:
                    return {"error": "候选媒体读取超时"}
                prefix.extend(chunk[: PROBE_BYTES - len(prefix)])
                if len(prefix) >= PROBE_BYTES:
                    break
            kind = media_kind(bytes(prefix), response.headers.get("content-type", ""))
            if not kind:
                return {"error": "候选地址未返回可识别的视频内容（可能是网页、错误响应或失效地址）"}
            return {"kind": kind, "http_status": response.status_code}


def _prepare_validation(result: dict) -> tuple[dict | None, dict | None]:
    out = dict(result)
    # A yt-dlp or you-get merge result describes formats, not a verified downloadable single file.
    merge_metadata = bool(out.get("needs_merge")) and out.get("extractor") in {"yt-dlp", "you-get"}
    browser_cookie_download = out.get("extractor") == "yt-dlp" and bool(current().cookies_from_browser)
    direct = out.get("direct_url")
    target = out.get("preview_direct_url") if merge_metadata else direct
    if not isinstance(target, str) or not target:
        if merge_metadata:
            out.update(
                media_verification="requires_merge",
                preview_available=False,
                preview_direct_url=None,
                media_warning=out.get("media_warning") or "该视频需要合并音视频轨道，暂无可用的单文件预览",
            )
            return out, None
        return {"ok": False, "error": "解析结果缺少可检查的媒体地址", "resolved_url": out.get("resolved_url")}, None
    headers = out.get("preview_http_headers") if merge_metadata and target != direct else None
    if headers is None:
        headers = out.get("http_headers") if target == direct else None
    return None, {
        "out": out,
        "target": target,
        "headers": headers,
        "merge_metadata": merge_metadata,
        "browser_cookie_download": browser_cookie_download,
        "direct": direct,
    }


def _optional_preview(ctx: dict, probe: dict) -> str | None:
    if probe.get("error") or ctx["merge_metadata"]:
        return None
    preview = ctx["out"].get("preview_direct_url")
    if isinstance(preview, str) and preview and preview != ctx["direct"]:
        return preview
    return None


def _finalize_validation(
    out: dict,
    probe: dict,
    *,
    preview_probe: dict | None,
    merge_metadata: bool,
    browser_cookie_download: bool,
    direct: str | None,
) -> dict:
    if probe.get("error"):
        if merge_metadata or browser_cookie_download:
            out.update(
                media_verification="preview_unavailable",
                media_warning=probe["error"],
                preview_available=False,
                preview_direct_url=None,
            )
            if browser_cookie_download:
                # Browser cookies are loaded by yt-dlp, not flattened into this HTTP probe.
                # Preserve format metadata and force a scoped yt-dlp download instead of
                # presenting the unverified address as an ordinary direct download.
                out.update(needs_merge=True, direct_url=None)
            return out
        return {
            "ok": False,
            "error": probe["error"],
            "media_verification": "unavailable",
            "resolved_url": out.get("resolved_url"),
        }
    kind = probe["kind"]
    manifest = kind in {"hls", "dash"}
    out.update(
        media_verification="manifest" if manifest else "header",
        preview_available=not manifest,
        _media_checked=True,
    )
    if not merge_metadata:
        if manifest:
            out.update(needs_merge=True, ext="m3u8" if kind == "hls" else "mpd")
        elif out.get("ext") not in {"mp4", "m4v", "mov", "webm", "flv", "ogg"}:
            out["ext"] = kind
        preview = out.get("preview_direct_url")
        if isinstance(preview, str) and preview and preview != direct:
            assert preview_probe is not None
            if preview_probe.get("error"):
                out.update(
                    preview_available=False,
                    preview_direct_url=None,
                    preview_http_headers={},
                    media_warning=out.get("media_warning") or preview_probe["error"],
                )
            elif preview_probe["kind"] in {"hls", "dash"}:
                out.update(
                    preview_available=False,
                    preview_direct_url=None,
                    preview_http_headers={},
                    media_warning=out.get("media_warning") or "候选预览地址返回了流媒体清单，暂不支持直接预览",
                )
            else:
                out.update(
                    preview_available=True,
                    preview_direct_url=preview,
                )
        else:
            # The verified direct resource is also the progressive preview resource.
            out["preview_direct_url"] = None if manifest else direct
    return out


def validate_result(result: dict) -> dict:
    if not result or not result.get("ok"):
        return result
    # Only our own validator sets this internal field, after checking a candidate.
    # WebParser validates each backend before racing; its enclosing worker must not re-probe it.
    if result.get("_media_checked") is True:
        return result
    violation = blocked_result_url(result)
    if violation:
        field, blocked = violation
        return {"ok": False, "blocked": True, "error": f"不支持会员/DRM 平台：{blocked}（{field}）"}
    early, ctx = _prepare_validation(result)
    if early is not None:
        return early
    assert ctx is not None
    out = ctx["out"]
    try:
        probe = _probe(ctx["target"], out.get("page_url"), ctx["headers"])
    except BlockedUrlError as error:
        return {"ok": False, "blocked": True, "error": str(error)}
    except Exception:
        probe = {"error": "候选媒体读取失败或超时，尚未确认可用"}
    preview_probe = None
    preview = _optional_preview(ctx, probe)
    if preview:
        try:
            preview_probe = _probe(preview, out.get("page_url"), out.get("preview_http_headers"))
        except BlockedUrlError as error:
            # Keep URL policy failures distinct from ordinary playback errors.
            return {"ok": False, "blocked": True, "error": str(error)}
        except Exception:
            preview_probe = {"error": "候选媒体读取失败或超时，尚未确认可用"}
    return _finalize_validation(
        out,
        probe,
        preview_probe=preview_probe,
        merge_metadata=ctx["merge_metadata"],
        browser_cookie_download=ctx["browser_cookie_download"],
        direct=ctx["direct"],
    )


async def validate_result_async(result: dict) -> dict:
    if not result or not result.get("ok"):
        return result
    if result.get("_media_checked") is True:
        return result
    violation = await async_blocked_result_url(result)
    if violation:
        field, blocked = violation
        return {"ok": False, "blocked": True, "error": f"不支持会员/DRM 平台：{blocked}（{field}）"}
    early, ctx = _prepare_validation(result)
    if early is not None:
        return early
    assert ctx is not None
    out = ctx["out"]
    try:
        probe = await _probe_async(ctx["target"], out.get("page_url"), ctx["headers"])
    except BlockedUrlError as error:
        return {"ok": False, "blocked": True, "error": str(error)}
    except Exception:
        probe = {"error": "候选媒体读取失败或超时，尚未确认可用"}
    preview_probe = None
    preview = _optional_preview(ctx, probe)
    if preview:
        try:
            preview_probe = await _probe_async(preview, out.get("page_url"), out.get("preview_http_headers"))
        except BlockedUrlError as error:
            # Keep URL policy failures distinct from ordinary playback errors.
            return {"ok": False, "blocked": True, "error": str(error)}
        except Exception:
            preview_probe = {"error": "候选媒体读取失败或超时，尚未确认可用"}
    return _finalize_validation(
        out,
        probe,
        preview_probe=preview_probe,
        merge_metadata=ctx["merge_metadata"],
        browser_cookie_download=ctx["browser_cookie_download"],
        direct=ctx["direct"],
    )
