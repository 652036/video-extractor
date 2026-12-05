"""Expand share short-links and build Douyin / Kuaishou URL variants."""

from __future__ import annotations

import re
import time
from urllib.parse import parse_qs, unquote_plus, urljoin, urlsplit, urlunsplit

from .config import MOBILE_UA, UA
from .network import policy_client
from .util import hostname_of, is_blocked, is_public_platform_url

SHORT_LINK_HOSTS = {
    "v.douyin.com",
    "v.kuaishou.com",
    "c.kuaishou.com",
    "b23.tv",
    "xhslink.com",
    "vm.tiktok.com",
    "vt.tiktok.com",
    "t.cn",
    "t.co",
    "m.tb.cn",
    "fb.watch",
    "redd.it",
    "v.redd.it",
}

SHORT_EXPAND_TIMEOUT = 10.0
MAX_SHORT_REDIRECTS = 5
_SHARE_REDIRECT_DOMAINS = (
    "douyin.com", "iesdouyin.com", "kuaishou.com", "kuaishouapp.com",
    "chenzhongtech.com", "kwai.com", "gifshow.com", "bilibili.com", "b23.tv",
    "xiaohongshu.com", "xhslink.com", "tiktok.com", "weibo.com", "weibo.cn",
    "t.cn", "t.co", "twitter.com", "x.com", "facebook.com", "fb.watch",
    "instagram.com", "instagr.am", "reddit.com", "redd.it", "vimeo.com",
    "youtube.com", "youtube-nocookie.com", "youtu.be", "tb.cn", "goofish.com",
    "taobao.com",
)

AWEME_RE = re.compile(
    r"/(?:share/)?(?:video|note|slides)/(\d+)|modal_id=(\d+)|aweme_id=(\d+)",
    re.I,
)
PHOTO_RE = re.compile(
    r"/(?:short-video|fw/photo|photo|f)/([A-Za-z0-9_-]+)|[?&]photoId=([A-Za-z0-9_-]+)",
    re.I,
)
XIANYU_ID_RE = re.compile(
    r"[?&](?:itemId|id)=(\d+)|/item/(\d+)|share\.detail\.(\d+)",
    re.I,
)
TB_JS_URL_RE = re.compile(
    r"""(?:var\s+url\s*=|location\.href\s*=)\s*['"](https?://[^'"]+)['"]""",
    re.I,
)


def _http_parts(url: str):
    try:
        parts = urlsplit(url)
        if (parts.scheme.lower() not in {"http", "https"} or not parts.hostname
                or parts.username or parts.password or parts.port not in {None, 80, 443}):
            return None
        return parts
    except ValueError:
        return None


def _on(host: str, domain: str) -> bool:
    return host == domain or host.endswith("." + domain)


def _without_query_keys(query: str, keys: set[str]) -> str:
    """Remove identity parameters while keeping every other query byte intact."""
    return "&".join(part for part in query.split("&")
                    if unquote_plus(part.partition("=")[0]) not in keys)


def canonical_media_url(url: str) -> str:
    """Normalize a few first-party aliases without requesting a page or changing IDs."""
    parts = _http_parts(url)
    if parts is None:
        return url
    host, path = hostname_of(url), parts.path
    query = parse_qs(parts.query)
    if _on(host, "bilibili.com") and (
        (host == "player.bilibili.com" and path.rstrip("/") == "/player.html")
        or re.fullmatch(r"/festival/[^/]+/?", path)
    ):
        bvid = next((value for value in query.get("bvid", [])
                     if re.fullmatch(r"BV[a-zA-Z0-9]{10}", value, re.I)), None)
        aid = next((value for value in query.get("aid", []) if value.isascii() and value.isdigit()), None)
        video_id = bvid or (f"av{aid}" if aid else None)
        if video_id:
            # p= and signed/tracking parameters survive exactly as supplied.
            return urlunsplit((parts.scheme, "www.bilibili.com", f"/video/{video_id}",
                               _without_query_keys(parts.query, {"bvid", "aid"}), parts.fragment))
    if _on(host, "xiaohongshu.com"):
        match = re.fullmatch(r"/user/profile/[a-zA-Z0-9]+/([a-zA-Z0-9]+)/?", path)
        if match:
            return urlunsplit((parts.scheme, "www.xiaohongshu.com", f"/explore/{match[1]}",
                               parts.query, parts.fragment))
    if _on(host, "instagr.am"):
        candidate = urlunsplit((parts.scheme, "www.instagram.com", path, parts.query, parts.fragment))
        if is_public_platform_url(candidate):
            return candidate
    if _on(host, "tiktok.com"):
        match = re.fullmatch(r"/(?:embed/v[23]|share/video)/(\d+)/?", path)
        if match:
            # The pinned yt-dlp already accepts /embed/<id>; preserve all options.
            return urlunsplit((parts.scheme, "www.tiktok.com", f"/embed/{match[1]}",
                               parts.query, parts.fragment))
    if _on(host, "facebook.com") and path == "/plugins/video.php":
        target = (query.get("href") or [None])[0]
        if isinstance(target, str) and _on(hostname_of(target), "facebook.com") and is_public_platform_url(target):
            return target
    return url


def is_share_url(url: str) -> bool:
    """Only recognized first-party short/share links are eligible for expansion."""
    parts = _http_parts(url)
    if parts is None:
        return False
    host, path = hostname_of(url), parts.path
    if host in SHORT_LINK_HOSTS:
        return bool(path.strip("/"))
    if _on(host, "tiktok.com"):
        return bool(re.fullmatch(r"/t/[a-zA-Z0-9_-]+/?", path))
    if _on(host, "facebook.com"):
        return bool(re.fullmatch(r"/share/(?:v|r)/[a-zA-Z0-9_-]+/?", path))
    if _on(host, "instagram.com"):
        return bool(re.fullmatch(r"/share/(?:reel/)?[a-zA-Z0-9_-]+/?", path))
    if _on(host, "reddit.com"):
        return bool(re.fullmatch(r"/r/[^/]+/s/[a-zA-Z0-9_-]+/?", path))
    return False


def _followable_share_target(url: str) -> bool:
    return _http_parts(url) is not None and any(
        _on(hostname_of(url), domain) for domain in _SHARE_REDIRECT_DOMAINS
    )


def is_douyin(url: str) -> bool:
    host = hostname_of(url)
    return any(
        host == suffix or host.endswith("." + suffix)
        for suffix in ("douyin.com", "iesdouyin.com")
    )


def is_kuaishou(url: str) -> bool:
    host = hostname_of(url)
    return any(
        host == s or host.endswith("." + s)
        for s in ("kuaishou.com", "kuaishouapp.com", "chenzhongtech.com", "kwai.com", "gifshow.com")
    )


def is_xianyu(url: str) -> bool:
    host = hostname_of(url)
    if host == "goofish.com" or host.endswith(".goofish.com"):
        return True
    if host == "2.taobao.com":
        return True
    if (host == "taobao.com" or host.endswith(".taobao.com")) and any(
        k in (url or "").lower() for k in ("idlefish", "xianyu", "goofish")
    ):
        return True
    return False


def is_cn_short_video(url: str) -> bool:
    return is_douyin(url) or is_kuaishou(url)


def aweme_id_of(url: str) -> str | None:
    m = AWEME_RE.search(url or "")
    if not m:
        return None
    return next((g for g in m.groups() if g), None)


def photo_id_of(url: str) -> str | None:
    m = PHOTO_RE.search(url or "")
    if not m:
        return None
    return next((g for g in m.groups() if g), None)


def xianyu_item_id_of(url: str) -> str | None:
    m = XIANYU_ID_RE.search(url or "")
    if not m:
        return None
    return next((g for g in m.groups() if g), None)


def extract_tb_js_redirect(html: str) -> str | None:
    m = TB_JS_URL_RE.search(html or "")
    if not m:
        return None
    return m.group(1).strip()


def _follow_tb_short(url: str, timeout: float = 10.0) -> str:
    """m.tb.cn short links embed the target URL in JS `var url = '...'` instead of HTTP 302."""
    try:
        current = url
        deadline = time.monotonic() + timeout
        with policy_client(follow_redirects=False, timeout=timeout, headers={"User-Agent": MOBILE_UA}) as client:
            for _ in range(MAX_SHORT_REDIRECTS):
                remain = deadline - time.monotonic()
                if remain <= 0:
                    break
                with client.stream("GET", current, timeout=remain) as resp:
                    if resp.status_code in {301, 302, 303, 307, 308}:
                        location = resp.headers.get("location")
                        if not location:
                            return current
                        target = urljoin(str(resp.url), location)
                        if is_blocked(target):
                            return target
                        if _http_parts(target) is None or hostname_of(target) != "m.tb.cn":
                            return target
                        current = target
                        continue

                    final = str(resp.url) or current
                    if hostname_of(final) != "m.tb.cn" and not hostname_of(final).endswith(".tb.cn"):
                        return final
                    buf = bytearray()
                    for chunk in resp.iter_bytes(8192):
                        buf.extend(chunk)
                        if len(buf) >= 32768 or time.monotonic() >= deadline:
                            break
                    target = extract_tb_js_redirect(buf.decode("utf-8", errors="replace"))
                    return target or final
        return current
    except Exception:
        return url


def _follow(url: str, ua: str, timeout: float = 10.0) -> str:
    try:
        current = url
        deadline = time.monotonic() + timeout
        with policy_client(follow_redirects=False, timeout=timeout, headers={"User-Agent": ua}) as client:
            for _ in range(MAX_SHORT_REDIRECTS):
                remain = deadline - time.monotonic()
                if remain <= 0:
                    break
                with client.stream("GET", current, timeout=remain) as resp:
                    if resp.status_code not in {301, 302, 303, 307, 308}:
                        return str(resp.url) or current
                    location = resp.headers.get("location")
                    if not location:
                        return current
                    target = urljoin(str(resp.url), location)
                    if is_blocked(target):
                        return target
                    target = canonical_media_url(target)
                    # Once a content page is identified, do not request it here:
                    # a login redirect could otherwise discard a usable video ID.
                    if is_public_platform_url(target) or not _followable_share_target(target):
                        return target
                    current = target
        return current
    except Exception:
        return url


def expand_share_url(url: str) -> str:
    """Follow v.douyin.com / v.kuaishou.com / m.tb.cn and common short-link redirects. Safe no-op on failure."""
    url = canonical_media_url(url)
    host = hostname_of(url)
    if host == "m.tb.cn" and is_share_url(url):
        followed = _follow_tb_short(url)
        if followed:
            url = followed
    elif is_share_url(url):
        deadline = time.monotonic() + SHORT_EXPAND_TIMEOUT
        first_ua = MOBILE_UA if is_douyin(url) or is_kuaishou(url) else UA
        for ua in (first_ua, UA if first_ua == MOBILE_UA else MOBILE_UA):
            remain = deadline - time.monotonic()
            if remain <= 0:
                break
            followed = _follow(url, ua, timeout=min(remain, SHORT_EXPAND_TIMEOUT / 2))
            if followed:
                url = followed
                if not is_share_url(url):
                    break
    url = canonical_media_url(url)
    if is_xianyu(url):
        iid = xianyu_item_id_of(url)
        if iid:
            return f"https://www.goofish.com/item?id={iid}"
    if is_kuaishou(url):
        pid = photo_id_of(url)
        if pid and ("chenzhongtech.com" in hostname_of(url) or hostname_of(url).startswith("v.")):
            return f"https://www.kuaishou.com/short-video/{pid}"
    return url


def variants_for(url: str) -> list[str]:
    """URL shapes worth trying. First item is the preferred guest-parse target."""
    expanded = expand_share_url(url)
    out: list[str] = []

    def add(u: str | None) -> None:
        if u and u not in out:
            out.append(u)

    add(url)
    add(expanded)
    if is_xianyu(url) or is_xianyu(expanded):
        iid = xianyu_item_id_of(expanded) or xianyu_item_id_of(url)
        if iid:
            add(f"https://www.goofish.com/item?id={iid}")
            add(f"https://h5.m.goofish.com/item?id={iid}")
    if is_douyin(url) or is_douyin(expanded):
        aid = aweme_id_of(expanded) or aweme_id_of(url)
        if aid:
            add(f"https://www.iesdouyin.com/share/video/{aid}")
            add(f"https://www.iesdouyin.com/share/note/{aid}")
            add(f"https://www.douyin.com/video/{aid}")
    if is_kuaishou(url) or is_kuaishou(expanded):
        pid = photo_id_of(expanded) or photo_id_of(url)
        if pid:
            add(f"https://www.kuaishou.com/short-video/{pid}")
            add(f"https://v.m.chenzhongtech.com/fw/photo/{pid}")
    return out or [url]


def ytdlp_url(url: str, expanded: str | None = None) -> str:
    """yt-dlp DouyinIE only matches www.douyin.com/video/<id>."""
    expanded = canonical_media_url(expanded or url)
    if _http_parts(expanded) is None:
        return expanded
    if is_xianyu(url) or is_xianyu(expanded):
        iid = xianyu_item_id_of(expanded) or xianyu_item_id_of(url)
        if iid:
            return f"https://www.goofish.com/item?id={iid}"
    if is_douyin(url) or is_douyin(expanded):
        aid = aweme_id_of(expanded) or aweme_id_of(url)
        if aid:
            return f"https://www.douyin.com/video/{aid}"
    if is_kuaishou(url) or is_kuaishou(expanded):
        pid = photo_id_of(expanded) or photo_id_of(url)
        if pid:
            return f"https://www.kuaishou.com/short-video/{pid}"
    # The ordinary Vimeo page uses the pinned extractor's broken macOS OAuth
    # client. Its first-party player supports the same public video without that
    # API call. Keep context-sensitive collection/review URLs unchanged.
    parts = _http_parts(expanded)
    if parts is not None and hostname_of(expanded) == "vimeo.com":
        match = re.fullmatch(r"/(\d+)(?:/([0-9a-f]{10}))?/?", parts.path, re.I)
        if match:
            query = parts.query
            unlisted_hash = match[2]
            if unlisted_hash:
                existing = parse_qs(query).get("h", [])
                if existing and any(value != unlisted_hash for value in existing):
                    return expanded
                if not existing:
                    query += ("&" if query else "") + "h=" + unlisted_hash
            return urlunsplit((parts.scheme, "player.vimeo.com", f"/video/{match[1]}", query, parts.fragment))
    return expanded or url
