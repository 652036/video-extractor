"""App constants. VIP/DRM hosts are refused before any extractor runs."""

from __future__ import annotations

import ipaddress
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parent.parent
DOWNLOAD_DIR = ROOT / "downloads"
STATIC_DIR = ROOT / "static"
COOKIE_UPLOAD_DIR = DOWNLOAD_DIR / ".cookies"
LUX_BIN = ROOT / "bin" / ("lux.exe" if sys.platform == "win32" else "lux")

DEFAULT_ALLOWED_HOSTS: tuple[str, ...] = ("127.0.0.1", "localhost", "::1")
_WILDCARD_HOSTS: frozenset[str] = frozenset({"*", "0.0.0.0", "::", "[::]"})


def parse_host_header(raw_host: str | None) -> str | None:
    """Strictly parse an HTTP Host header and return its normalized hostname."""
    if not raw_host:
        return None
    cleaned = raw_host.strip()
    if not cleaned or any(ch.isspace() for ch in cleaned):
        return None
    if any(ch in cleaned for ch in ("/", "?", "#", "@", "\\", "*")):
        return None
    if cleaned.startswith("[") and cleaned.partition("]")[2][:1] not in ("", ":"):
        return None
    if cleaned.endswith(":"):
        return None
    try:
        parsed = urlsplit(f"http://{cleaned}")
        if (
            parsed.path
            or parsed.query
            or parsed.fragment
            or parsed.username is not None
            or parsed.password is not None
        ):
            return None
        port = parsed.port
        if port is not None and not (1 <= port <= 65535):
            return None
        hostname = (parsed.hostname or "").lower()
    except ValueError:
        return None
    if not hostname:
        return None
    try:
        hostname = str(ipaddress.ip_address(hostname))
    except ValueError:
        pass
    return hostname


def _normalize_allowed_host_entry(raw: str | None) -> str | None:
    """Normalize an operator-configured host entry, rejecting wildcards."""
    if not raw:
        return None
    cleaned = raw.strip()
    if not cleaned or "*" in cleaned or cleaned.lower() in _WILDCARD_HOSTS:
        return None
    # Support bare IPv6 addresses in env vars (e.g. VIDEO_EXTRACTOR_HOST=::1)
    if ":" in cleaned and not cleaned.startswith("["):
        try:
            addr = ipaddress.ip_address(cleaned)
        except ValueError:
            pass
        else:
            if addr.is_unspecified:
                return None
            return str(addr)
    hostname = parse_host_header(cleaned)
    if not hostname or hostname in _WILDCARD_HOSTS:
        return None
    try:
        if ipaddress.ip_address(hostname).is_unspecified:
            return None
    except ValueError:
        pass
    return hostname


def get_allowed_hosts() -> frozenset[str]:
    """Return the normalized allowlist of permitted Host header hostnames."""
    allowed: set[str] = set(DEFAULT_ALLOWED_HOSTS)

    configured_host = _normalize_allowed_host_entry(os.environ.get("VIDEO_EXTRACTOR_HOST"))
    if configured_host:
        allowed.add(configured_host)

    extra_hosts = os.environ.get("VIDEO_EXTRACTOR_ALLOWED_HOSTS") or ""
    for item in extra_hosts.split(","):
        normalized = _normalize_allowed_host_entry(item)
        if normalized:
            allowed.add(normalized)

    return frozenset(allowed)

ENGINE_TIMEOUT = 25.0
OVERALL_TIMEOUT = 30.0
SHARE_TIMEOUT = 12.0
BROWSER_TIMEOUT = 25.0
CN_OVERALL_TIMEOUT = 95.0
DOWNLOAD_TIMEOUT = 180.0
MAX_DOWNLOAD_BYTES = 800 * 1024 * 1024
MAX_STORAGE_BYTES = 2 * 1024 * 1024 * 1024
MAX_PARSE_REQUESTS = 2
MAX_EXTRACT_WORKERS = 8
MAX_DOWNLOAD_WORKERS = 1
MAX_DOWNLOAD_STREAMS = 4
MAX_PREVIEW_STREAMS = 8
MAX_PREVIEW_BYTES = 128 * 1024 * 1024
PREVIEW_TIMEOUT = 120.0
DOWNLOAD_RESPONSE_TIMEOUT = 600.0
CLEANUP_INTERVAL = 60.0
PARSE_REQUESTS_PER_MINUTE = 12
DOWNLOAD_REQUESTS_PER_MINUTE = 6
PREVIEW_REQUESTS_PER_MINUTE = 120

# Optional local cookies. Never fetched from a website.
# Netscape file: VIDEO_EXTRACTOR_COOKIES=/path/to/cookies.txt
# Browser (this machine only): VIDEO_EXTRACTOR_COOKIES_FROM_BROWSER=chrome
COOKIES_FILE = (
    os.environ.get("VIDEO_EXTRACTOR_COOKIES")
    or os.environ.get("COOKIES_FILE")
    or ""
).strip() or None
COOKIES_FROM_BROWSER = (
    os.environ.get("VIDEO_EXTRACTOR_COOKIES_FROM_BROWSER")
    or os.environ.get("COOKIES_FROM_BROWSER")
    or ""
).strip() or None

BROWSER_CHOICES = (
    "chrome",
    "chromium",
    "firefox",
    "edge",
    "brave",
    "opera",
    "safari",
    "vivaldi",
    "whale",
)

# hostname suffix -> display name. Matched on hostname (and sometimes path).
BLOCKED_HOSTS: dict[str, str] = {
    "v.qq.com": "腾讯视频",
    "film.qq.com": "腾讯视频",
    "wetv.vip": "腾讯视频",
    "wetv.video": "腾讯视频",
    "iqiyi.com": "爱奇艺",
    "iq.com": "爱奇艺",
    "youku.com": "优酷",
    "soku.com": "优酷",
    "mgtv.com": "芒果TV",
    "hunantv.com": "芒果TV",
    "netflix.com": "Netflix",
    "disneyplus.com": "Disney+",
    "disney.com": "Disney+",
    "hbo.com": "HBO",
    "hbomax.com": "HBO",
    "max.com": "HBO",
    "primevideo.com": "Prime Video",
    "tv.apple.com": "Apple TV+",
    "paramountplus.com": "Paramount+",
    "peacocktv.com": "Peacock",
    "crunchyroll.com": "Crunchyroll",
    "spotify.com": "Spotify",
    "hulu.com": "Hulu",
}

# 视频号: refuse login/MITM style capture
WECHAT_CHANNELS_HINTS = (
    "channels.weixin.qq.com",
    "finder.video.qq.com",
    "weixin.qq.com/sph",
    "weixin.qq.com/tv",
)

# videofetch/videodl: only public-UGC site clients. No VIP movie clients.
VIDEOFETCH_ALLOW = [
    "DouyinVideoClient",
    "KuaishouVideoClient",
    "RednoteVideoClient",
    "WeiboVideoClient",
    "BilibiliVideoClient",
    "YouTubeVideoClient",
    "RedditVideoClient",
    "WeishiVideoClient",
    "XiguaVideoClient",
    "PipixVideoClient",
    "AcFunVideoClient",
    "HaokanVideoClient",
    "ZhihuVideoClient",
    "BaiduTiebaVideoClient",
    "MeipaiVideoClient",
    "ZuiyouVideoClient",
    "PipigaoxiaoVideoClient",
    "TedVideoClient",
    "DailyMotionVideoClient",
    "OasisVideoClient",
    "SinaVideoClient",
    "XinpianchangVideoClient",
    "PearVideoClient",
    "DuxiaoshiVideoClient",
    "HuyaVideoClient",
    "SixRoomVideoClient",
    "DongchediVideoClient",
    "RutubeVideoClient",
]

PLATFORM_HINTS = (
    ("douyin.com", "抖音"),
    ("iesdouyin.com", "抖音"),
    ("tiktok.com", "TikTok"),
    ("bilibili.com", "哔哩哔哩"),
    ("b23.tv", "哔哩哔哩"),
    ("kuaishou.com", "快手"),
    ("kuaishouapp.com", "快手"),
    ("chenzhongtech.com", "快手"),
    ("kwai.com", "快手"),
    ("gifshow.com", "快手"),
    ("xiaohongshu.com", "小红书"),
    ("xhslink.com", "小红书"),
    ("goofish.com", "闲鱼"),
    ("2.taobao.com", "闲鱼"),
    ("weibo.com", "微博"),
    ("weibo.cn", "微博"),
    ("video.weibo.com", "微博"),
    ("youtube.com", "YouTube"),
    ("youtu.be", "YouTube"),
    ("instagram.com", "Instagram"),
    ("twitter.com", "X"),
    ("x.com", "X"),
    ("facebook.com", "Facebook"),
    ("fb.watch", "Facebook"),
    ("reddit.com", "Reddit"),
    ("redd.it", "Reddit"),
    ("vimeo.com", "Vimeo"),
)

UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
)

MOBILE_UA = (
    "Mozilla/5.0 (iPhone; CPU iPhone OS 16_0 like Mac OS X) "
    "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.0 "
    "Mobile/15E148 Safari/604.1"
)
