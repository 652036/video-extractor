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
    # A slash or punctuation at the end of a query can be part of a signature.
    # CJK share-text punctuation is already excluded by URL_RE; do not guess at
    # the boundary of an opaque query/fragment payload.
    url = url.strip()
    if "?" not in url and "#" not in url:
        url = url.rstrip(TRAIL_PUNCT).rstrip("/").rstrip(TRAIL_PUNCT)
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
        if parsed.scheme.lower() not in {"http", "https"} or parsed.username or parsed.password:
            return False
        # Accessing port also rejects malformed authority syntax.
        if parsed.port not in {None, 80, 443}:
            return False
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
        return bool(re.fullmatch(r"/(?:@[^/]+/video|embed(?:/v[23])?|share/video)/\d+/?", path))
    if on("bilibili.com"):
        return bool(re.fullmatch(r"/video/(?:bv[a-z0-9]+|av\d+)/?", path)) or (
            bool(re.fullmatch(r"/festival/[^/]+/?", path))
            and any(re.fullmatch(r"BV[a-zA-Z0-9]{10}", value, re.I) for value in query.get("bvid", []))
        )
    if on("xiaohongshu.com"):
        return bool(re.fullmatch(r"/(?:explore|discovery/item)/[a-z0-9]+/?", path))
    if on("goofish.com") or host == "2.taobao.com":
        return "/item" in path and bool(query.get("id") or query.get("itemId"))
    if on("weibo.com") or on("weibo.cn"):
        video_id = r"\d+:(?:[0-9a-f]{32}|\d{16,})"
        return (
            bool(re.fullmatch(r"/(?:status|detail|\d+)/[a-z0-9]+/?", path))
            or bool(re.fullmatch(rf"/tv/show/{video_id}/?", path))
            or (host == "video.weibo.com" and path.rstrip("/") == "/show"
                and any(re.fullmatch(video_id, value, re.I) for value in query.get("fid", [])))
        )
    if on("youtube.com"):
        return (
            (path == "/watch" and bool(query.get("v")))
            or bool(re.fullmatch(r"/(?:shorts|embed|live|v)/[a-z0-9_-]{6,}/?", path))
        )
    if host == "youtu.be":
        return bool(re.fullmatch(r"/[a-z0-9_-]{6,}/?", path))
    if on("youtube-nocookie.com"):
        return bool(re.fullmatch(r"/embed/[a-z0-9_-]{6,}/?", path))
    if on("instagram.com"):
        return bool(re.fullmatch(r"/(?!(?:share)/)(?:[^/]+/)?(?:p|reel|reels|tv)/[a-z0-9_-]+(?:/embed(?:/captioned)?)?/?", path))
    if on("twitter.com") or on("x.com"):
        return bool(re.fullmatch(
            r"/(?:(?:[a-z0-9_]+|i/web)/status(?:es)?|statuses)/\d+(?:/(?:video|photo)/\d+)?/?", path,
        )) or bool(re.fullmatch(r"/i/(?:cards/tfw/v1|videos(?:/tweet)?)/\d+/?", path))
    if on("facebook.com"):
        return (
            (path.rstrip("/") in {"/watch", "/video.php"}
             and any(re.fullmatch(r"\d+", value) for value in query.get("v", [])))
            or bool(re.fullmatch(r"/(?:reel|[^/]+/videos(?:/[^/]+)?)/\d+/?", path))
        )
    if on("reddit.com"):
        return bool(re.fullmatch(r"/(?:(?:r|user)/[^/]+/)?comments/[a-z0-9]+(?:/[^/]*)?/?", path))
    if on("vimeo.com"):
        return bool(
            re.fullmatch(
                r"/(?:video/|channels/[^/]+/|groups/[^/]+/videos/|manage/videos/|(?:album|showcase)/\d+/video/)?\d+(?:/[a-z0-9]+)?/?",
                path,
            )
        )
    return False


def platform_of(url: str, extractor_key: str | None = None) -> str:
    host = hostname_of(url)
    if host == "youtube-nocookie.com" or host.endswith(".youtube-nocookie.com"):
        return "YouTube"
    if host == "instagr.am" or host.endswith(".instagr.am"):
        return "Instagram"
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
    # A revoked extractor application's OAuth credentials are not evidence that
    # the requested public video requires the user's account cookies.
    if any(key in text for key in (
        "oauth token", "client_credentials", "invalid client", "invalid_client",
        "tls fingerprint", "tls/ssl fingerprint", "certificate_verify_failed", "ssl certificate",
    )):
        return False
    keys = (
        "sign in",
        "login required",
        "logged-in",
        "log in",
        "fresh cookies",
        "cookies are needed",
        "cookies are required",
        "requires cookies",
        "need cookies",
        "provide cookies",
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
