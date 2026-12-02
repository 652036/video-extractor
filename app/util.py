"""Helpers: URL extract, blocklist, filename sanitize, logging-safe host."""

from __future__ import annotations

import re
from urllib.parse import parse_qs, unquote, urlparse

from .config import BLOCKED_HOSTS, PLATFORM_HINTS, WECHAT_CHANNELS_HINTS

# Stop before whitespace, HTML delimiters, or CJK/full-width characters common in CN share slogans.
URL_RE = re.compile(
    r"https?://[^\s<>\"'`\u2000-\u206f\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]+",
    re.IGNORECASE,
)
TRAIL_PUNCT = ".,;:!?)]}>\"'`，。；：！？、）】」』》…／"


def extract_url(text: str) -> str | None:
    if not text:
        return None
    raw = text.strip()
    # Handle fully percent-encoded URLs (e.g. https%3A%2F%2F...) without corrupting normal query strings.
    if re.match(r"^https?%3a%2f%2f", raw, re.IGNORECASE):
        raw = unquote(raw)
    m = URL_RE.search(raw)
    if not m:
        return None
    return _clean_url(m.group(0))


def _clean_url(url: str) -> str:
    # Decoding an entire URL changes reserved delimiters and signed payloads.
    # Remove surrounding share-text punctuation without touching percent escapes.
    url = url.strip().rstrip(TRAIL_PUNCT)
    # Chinese share links sometimes trail with stray slashes before punctuation
    url = url.rstrip("/").rstrip(TRAIL_PUNCT)
    if "://" in url:
        scheme, rest = url.split("://", 1)
        url = scheme.lower() + "://" + rest
    return url


def hostname_of(url: str) -> str:
    try:
        host = (urlparse(url).hostname or "").lower().rstrip(".")
    except Exception:
        return ""
    if host.startswith("www."):
        host = host[4:]
    return host


def is_blocked(url: str) -> str | None:
    lowered = url.lower()
    for hint in WECHAT_CHANNELS_HINTS:
        if hint in lowered:
            return "微信视频号（不支持登录抓取 / MITM）"
    host = hostname_of(url)
    if not host:
        return None
    for suffix, name in BLOCKED_HOSTS.items():
        if host == suffix or host.endswith("." + suffix):
            return name
    # amazon prime video paths
    if (host == "amazon.com" or host.endswith(".amazon.com")) and any(
        p in lowered for p in ("/prime", "/gp/video", "/amazonvideo")
    ):
        return "Prime Video"
    return None


def is_public_platform_url(url: str) -> bool:
    """Whether an opaque extractor may receive this recognized public-media page URL."""
    host = hostname_of(url)
    try:
        parsed = urlparse(url)
    except Exception:
        return False
    path = parsed.path.lower()
    query = parse_qs(parsed.query)

    def on(domain: str) -> bool:
        return host == domain or host.endswith("." + domain)

    if on("douyin.com") or on("iesdouyin.com"):
        return bool(re.fullmatch(r"/(?:share/)?(?:video|note|slides)/\d+/?", path))
    if any(on(domain) for domain in ("kuaishou.com", "kuaishouapp.com", "chenzhongtech.com", "kwai.com", "gifshow.com")):
        return bool(re.fullmatch(r"/(?:short-video|photo|fw/photo)/[a-z0-9_-]+/?", path))
    if on("tiktok.com"):
        return bool(re.fullmatch(r"/@[^/]+/video/\d+/?", path))
    if on("bilibili.com"):
        return bool(re.fullmatch(r"/video/(?:bv[a-z0-9]+|av\d+)/?", path))
    if on("xiaohongshu.com"):
        return bool(re.fullmatch(r"/(?:explore|discovery/item)/[a-z0-9]+/?", path))
    if on("goofish.com") or host == "2.taobao.com":
        return "/item" in path and bool(query.get("id") or query.get("itemId"))
    if on("weibo.com") or on("weibo.cn"):
        return bool(re.fullmatch(r"/(?:status|detail|tv/show)/[a-z0-9]+/?", path))
    if on("youtube.com"):
        return (
            (path == "/watch" and bool(query.get("v")))
            or bool(re.fullmatch(r"/(?:shorts|embed|live|v)/[a-z0-9_-]{6,}/?", path))
        )
    if host == "youtu.be":
        return bool(re.fullmatch(r"/[a-z0-9_-]{6,}/?", path))
    if on("instagram.com"):
        return bool(re.fullmatch(r"/(?:p|reel|reels|tv)/[a-z0-9_-]+/?", path))
    if on("twitter.com") or host == "x.com":
        return bool(re.fullmatch(r"/[^/]+/status(?:es)?/\d+/?", path))
    if on("facebook.com"):
        return (
            (path.rstrip("/") == "/watch" and bool(query.get("v")))
            or bool(re.fullmatch(r"/(?:reel|[^/]+/videos)/[a-z0-9_-]+/?", path))
        )
    if host == "fb.watch":
        return path.strip("/") != ""
    if on("reddit.com"):
        return bool(re.fullmatch(r"/r/[^/]+/comments/[a-z0-9]+(?:/[^/]*)?/?", path))
    if host == "redd.it":
        return path.strip("/") != ""
    if on("vimeo.com"):
        return bool(
            re.fullmatch(
                r"/(?:video/|channels/[^/]+/|groups/[^/]+/videos/|manage/videos/)?\d+(?:/[a-z0-9]+)?/?",
                path,
            )
        )
    return False


def platform_of(url: str, extractor_key: str | None = None) -> str:
    host = hostname_of(url)
    for suffix, name in PLATFORM_HINTS:
        if host == suffix or host.endswith("." + suffix):
            return name
    if extractor_key:
        mapping = {
            "Youtube": "YouTube",
            "Douyin": "抖音",
            "TikTok": "TikTok",
            "BiliBili": "哔哩哔哩",
            "Kuaishou": "快手",
            "XiaoHongShu": "小红书",
            "Xianyu": "闲鱼",
            "Weibo": "微博",
            "Instagram": "Instagram",
            "Twitter": "X",
            "Facebook": "Facebook",
            "Reddit": "Reddit",
            "Vimeo": "Vimeo",
        }
        return mapping.get(extractor_key, extractor_key)
    return host or "未知"


def sanitize_filename(name: str, fallback: str = "video") -> str:
    name = (name or "").strip()
    name = re.sub(r"[\\/:*?\"<>|\x00-\x1f]", "_", name)
    name = re.sub(r"\s+", " ", name).strip(" .")
    if not name:
        name = fallback
    return name[:180]


def looks_like_login_error(msg: str) -> bool:
    text = (msg or "").lower()
    keys = (
        "sign in",
        "login required",
        "log in",
        "cookies",
        "cookie",
        "authentication",
        "unauthorized",
        "http error 401",
        "not a bot",
        "private video",
        "login",
        "登录",
        "需要登录",
    )
    return any(k in text for k in keys)


def is_hls(url: str | None) -> bool:
    if not url:
        return False
    u = url.lower()
    return ".m3u8" in u or "m3u8" in u.split("?")[0]
