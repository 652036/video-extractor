"""Public image posts. Only local job URLs leave the service; no video or cookie fallback."""

from __future__ import annotations

import json
import re
from html.parser import HTMLParser
from urllib.parse import urljoin, urlsplit

import anyio
import httpx

from .config import UA
from .engines.sharepage import _target_detail
from .network import ensure_allowed_url_static, policy_async_client
from .urls import aweme_id_of, is_douyin
from .util import hostname_of

MAX_PAGE_BYTES = 2 * 1024 * 1024
MAX_IMAGE_BYTES = 16 * 1024 * 1024
MAX_IMAGES = 30
EXTENSIONS = {"image/jpeg": "jpg", "image/png": "png", "image/gif": "gif", "image/webp": "webp"}


def _image_url(base: str, raw: object) -> str | None:
    if not isinstance(raw, str) or not raw.strip() or len(raw) > 8192:
        return None
    try:
        url = urljoin(base, raw.strip()).partition("#")[0]
        if not url or url == base.partition("#")[0] or len(url) > 8192:
            return None
        ensure_allowed_url_static(url)
        return url
    except ValueError:
        return None


class _Post(HTMLParser):
    def __init__(self, base: str):
        super().__init__()
        self.base = base
        self.depth = 0
        self.in_script = False
        self.gallery: dict[str, None] = {}
        self.article: dict[str, None] = {}
        self.og: dict[str, None] = {}
        self.twitter: dict[str, None] = {}

    def add(self, group, *sources):
        if len(group) >= MAX_IMAGES:
            return
        for raw in sources:
            url = _image_url(self.base, raw)
            if url:
                group[url] = None
                break

    def handle_starttag(self, tag, attrs):
        a = dict(attrs)
        if tag == "article":
            self.depth += 1
        elif tag == "script":
            self.in_script = True
        elif tag == "img" and self.depth:
            self.add(self.article, a.get("data-original"), a.get("data-src"), a.get("src"))
        elif tag == "meta":
            key = (a.get("property") or a.get("name") or "").strip().lower()
            if key in {"og:image", "og:image:url"}:
                self.add(self.og, a.get("content"))
            elif key in {"twitter:image", "twitter:image:src"}:
                self.add(self.twitter, a.get("content"))

    def handle_endtag(self, tag):
        if tag == "article":
            self.depth = max(0, self.depth - 1)
        elif tag == "script":
            self.in_script = False

    def handle_data(self, data):
        if not self.in_script or self.gallery:
            return
        # Only public JSON for the requested post. Never execute page scripts,
        # infer CDN URLs, or harvest recommendations and unrelated feed items.
        host = hostname_of(self.base)
        if is_douyin(self.base):
            marker = "window._ROUTER_DATA"
            target = aweme_id_of(self.base)
            keys, field = ("aweme_id", "awemeId"), "images"
        elif host == "xiaohongshu.com" or host.endswith(".xiaohongshu.com"):
            marker = "window.__INITIAL_STATE__"
            match = re.fullmatch(r"/(?:explore|discovery/item)/([a-zA-Z0-9]+)/?", urlsplit(self.base).path)
            target = match[1] if match else None
            keys, field = ("noteId",), "imageList"
        else:
            return
        lhs, _, rhs = data.partition("=")
        if not target or lhs.strip() != marker:
            return
        try:
            state = json.loads(rhs.strip().removesuffix(";"))
        except (ValueError, RecursionError):
            return
        item = _target_detail([state], target, keys, set(), lambda obj: isinstance(obj.get(field), list))
        if not item:
            return
        for image in item[field][:MAX_IMAGES]:
            if not isinstance(image, dict):
                continue
            urls = image.get("url_list") or image.get("urlList")
            if isinstance(urls, list):
                self.add(self.gallery, *urls[:5])
            else:
                self.add(self.gallery, image.get("urlDefault"), image.get("url"))


def post_images(url: str, content: bytes) -> tuple[str, list[str]]:
    parser = _Post(url)
    try:
        parser.feed(content.decode("utf-8", errors="replace"))
        parser.close()
    except AssertionError as exc:  # malformed HTML declaration
        raise ValueError("Invalid HTML") from exc
    for name, group in (("gallery", parser.gallery), ("article", parser.article),
                        ("metadata", parser.og or parser.twitter)):
        if group:
            return name, list(group)
    return "metadata", []


def _check_image(mime: str, data: bytes, *, probe: bool) -> None:
    # Restrict the response to known raster signatures. Never serve HTML or SVG.
    if mime == "image/jpeg":
        ok = data.startswith(b"\xff\xd8\xff") and (probe or data.rstrip().endswith(b"\xff\xd9"))
    elif mime == "image/png":
        ok = data.startswith(b"\x89PNG\r\n\x1a\n") and (probe or data.endswith(b"IEND\xaeB`\x82"))
    elif mime == "image/webp":
        ok = data.startswith(b"RIFF") and data[8:12] == b"WEBP" and (
            probe or int.from_bytes(data[4:8], "little") + 8 == len(data)
        )
    elif mime == "image/gif":
        ok = data.startswith((b"GIF87a", b"GIF89a")) and (probe or data.endswith(b";"))
    else:
        ok = False
    if not ok:
        raise ValueError("Invalid image")


async def _read(response: httpx.Response, *, discover: bool) -> tuple[str, bytes]:
    mime = response.headers.get("content-type", "").partition(";")[0].strip().lower()
    html = discover and mime in {"text/html", "application/xhtml+xml"}
    if response.status_code != 200 or (not html and mime not in EXTENSIONS):
        raise ValueError("Not a public image or post")
    if response.headers.get("content-encoding", "identity").lower() != "identity":
        raise ValueError("Unsupported encoding")
    limit = MAX_PAGE_BYTES if html else MAX_IMAGE_BYTES
    size = int(response.headers.get("content-length", "0"))
    if not 0 <= size <= limit:
        raise ValueError("Invalid size")
    probe = discover and not html
    body = bytearray()
    async for chunk in response.aiter_bytes(chunk_size=32 if probe else 65536):
        if len(body) + len(chunk) > limit:
            raise ValueError("Too large")
        body.extend(chunk)
        if probe:
            break
    if not probe and size and size != len(body):
        raise ValueError("Incomplete content")
    if not html:
        _check_image(mime, body, probe=probe)
    return mime, bytes(body)


async def fetch(url: str, *, discover: bool = False) -> tuple[str, str, bytes]:
    """Check each hop using the pinned transport. Don't read redirect bodies or replay cookies."""
    headers = {"User-Agent": UA, "Accept-Encoding": "identity"}
    with anyio.fail_after(25):
        async with policy_async_client(headers=headers, timeout=10, trust_env=False) as client:
            for _ in range(6):
                ensure_allowed_url_static(url)
                client.cookies.clear()
                async with client.stream("GET", url, follow_redirects=False) as response:
                    if response.has_redirect_location:
                        url = urljoin(str(response.url), response.headers["location"])
                        continue
                    mime, content = await _read(response, discover=discover)
                    return str(response.url), mime, content
    raise ValueError("Too many redirects")


async def discover_images(url: str) -> tuple[str, list[str]]:
    final, mime, content = await fetch(url, discover=True)
    if mime in EXTENSIONS:
        return "direct", [final]
    return await anyio.to_thread.run_sync(post_images, final, content)
