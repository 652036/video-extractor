"""Public image posts. Only local job URLs leave the service; no video or cookie fallback."""

from __future__ import annotations

from http.cookiejar import CookieJar, DefaultCookiePolicy
import json
import re
import tempfile
import threading
from html.parser import HTMLParser
from urllib.parse import urljoin, urlsplit

import anyio
import httpx

from .config import MAX_DOWNLOAD_STREAMS, UA
from .engines.sharepage import _target_detail
from .network import ensure_allowed_url_static, policy_async_client
from .urls import aweme_id_of, is_douyin
from .util import hostname_of

MAX_PAGE_BYTES = 2 * 1024 * 1024
MAX_IMAGE_BYTES = 16 * 1024 * 1024
MAX_IMAGES = 30
SPOOL_MAX_MEMORY = 512 * 1024
STREAM_CHUNK_BYTES = 64 * 1024
EXTENSIONS = {"image/jpeg": "jpg", "image/png": "png", "image/gif": "gif", "image/webp": "webp"}

_ASCII_WHITESPACE = frozenset(b" \t\n\r\x0b\x0c")
_HEADER_BYTES = 12
_TAIL_BYTES = 8
_LIMITS = httpx.Limits(
    max_connections=MAX_DOWNLOAD_STREAMS * 2,
    max_keepalive_connections=MAX_DOWNLOAD_STREAMS,
    keepalive_expiry=30.0,
)
_CLIENT: httpx.AsyncClient | None = None


class _NoStoreCookiePolicy(DefaultCookiePolicy):
    """Prevent the shared image client from storing or sending any cookies."""

    def set_ok(self, cookie, request) -> bool:
        return False

    def return_ok(self, cookie, request) -> bool:
        return False


def _get_client() -> httpx.AsyncClient:
    global _CLIENT
    if _CLIENT is None or _CLIENT.is_closed:
        _CLIENT = policy_async_client(
            headers={"User-Agent": UA, "Accept-Encoding": "identity"},
            timeout=10,
            trust_env=False,
            follow_redirects=False,
            limits=_LIMITS,
            cookies=CookieJar(policy=_NoStoreCookiePolicy()),
        )
    return _CLIENT


async def close_client() -> None:
    """Close the shared image HTTP client."""
    global _CLIENT
    client, _CLIENT = _CLIENT, None
    if client is not None and not client.is_closed:
        await client.aclose()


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


def _check_image(mime: str, data: bytes | bytearray | memoryview, *, probe: bool) -> None:
    # Restrict the response to known raster signatures. Never serve HTML or SVG.
    with memoryview(data) as view:
        if mime == "image/jpeg":
            end = len(view)
            while end > 0 and view[end - 1] in _ASCII_WHITESPACE:
                end -= 1
            ok = view[:3] == b"\xff\xd8\xff" and (
                probe or (end >= 2 and view[end - 2:end] == b"\xff\xd9")
            )
        elif mime == "image/png":
            ok = view[:8] == b"\x89PNG\r\n\x1a\n" and (probe or view[-8:] == b"IEND\xaeB`\x82")
        elif mime == "image/webp":
            ok = view[:4] == b"RIFF" and view[8:12] == b"WEBP" and (
                probe or int.from_bytes(view[4:8], "little") + 8 == len(view)
            )
        elif mime == "image/gif":
            ok = (view[:6] == b"GIF87a" or view[:6] == b"GIF89a") and (probe or view[-1:] == b";")
        else:
            ok = False
    if not ok:
        raise ValueError("Invalid image")


class _ImageValidator:
    """Incrementally validate raster headers from the first chunk and trailers via a rolling tail."""

    def __init__(self, mime: str, *, probe: bool) -> None:
        if mime not in EXTENSIONS:
            raise ValueError("Invalid image")
        self.mime = mime
        self.probe = probe
        self.total = 0
        self.header = bytearray()
        self.header_checked = False
        self.tail = b""
        self.prev_last_byte = b""
        self.jpeg_tail = b""

    def feed(self, chunk: bytes) -> None:
        if not chunk:
            return
        self.total += len(chunk)
        if len(self.header) < _HEADER_BYTES:
            need = _HEADER_BYTES - len(self.header)
            self.header.extend(chunk[:need])
        self._check_header(final=False)
        if self.probe:
            return
        if self.mime == "image/jpeg":
            with memoryview(chunk) as mv:
                end = len(mv)
                while end > 0 and mv[end - 1] in _ASCII_WHITESPACE:
                    end -= 1
                if end >= 2:
                    self.jpeg_tail = bytes(mv[end - 2:end])
                elif end == 1:
                    self.jpeg_tail = self.prev_last_byte + bytes(mv[0:1])
                self.prev_last_byte = bytes(mv[-1:])
        elif self.mime in {"image/png", "image/gif"}:
            if len(chunk) >= _TAIL_BYTES:
                self.tail = chunk[-_TAIL_BYTES:]
            else:
                self.tail = (self.tail + chunk)[-_TAIL_BYTES:]

    def _check_header(self, *, final: bool) -> None:
        if self.header_checked:
            return
        h = self.header
        if self.mime == "image/jpeg":
            if len(h) < 3:
                if final or not b"\xff\xd8\xff".startswith(h):
                    raise ValueError("Invalid image")
                return
            if h[:3] != b"\xff\xd8\xff":
                raise ValueError("Invalid image")
            self.header_checked = True
        elif self.mime == "image/png":
            if len(h) < 8:
                if final or not b"\x89PNG\r\n\x1a\n".startswith(h):
                    raise ValueError("Invalid image")
                return
            if h[:8] != b"\x89PNG\r\n\x1a\n":
                raise ValueError("Invalid image")
            self.header_checked = True
        elif self.mime == "image/gif":
            if len(h) < 6:
                if final or not (b"GIF87a".startswith(h) or b"GIF89a".startswith(h)):
                    raise ValueError("Invalid image")
                return
            if h[:6] not in (b"GIF87a", b"GIF89a"):
                raise ValueError("Invalid image")
            self.header_checked = True
        elif self.mime == "image/webp":
            if len(h) < 12:
                if (
                    final
                    or (len(h) >= 4 and h[:4] != b"RIFF")
                    or (len(h) < 4 and not b"RIFF".startswith(h))
                ):
                    raise ValueError("Invalid image")
                return
            if h[:4] != b"RIFF" or h[8:12] != b"WEBP":
                raise ValueError("Invalid image")
            self.header_checked = True

    def finish(self) -> None:
        self._check_header(final=True)
        if not self.header_checked:
            raise ValueError("Invalid image")
        if self.probe:
            return
        if self.mime == "image/jpeg":
            ok = self.jpeg_tail == b"\xff\xd9"
        elif self.mime == "image/png":
            ok = self.tail == b"IEND\xaeB`\x82"
        elif self.mime == "image/gif":
            ok = self.tail.endswith(b";")
        elif self.mime == "image/webp":
            ok = int.from_bytes(self.header[4:8], "little") + 8 == self.total
        else:
            ok = False
        if not ok:
            raise ValueError("Invalid image")


class SpooledImage:
    """Validated image payload backed by an unlinked anonymous SpooledTemporaryFile."""

    def __init__(
        self,
        url: str,
        mime: str,
        size: int,
        file: tempfile.SpooledTemporaryFile[bytes],
    ) -> None:
        self.url = url
        self.mime = mime
        self.size = size
        self._file = file
        self._closed = False
        self._lock = threading.Lock()

    @property
    def closed(self) -> bool:
        with self._lock:
            return self._closed

    @property
    def is_rolled(self) -> bool:
        return bool(getattr(self._file, "_rolled", True))

    def read_chunk(self, size: int = STREAM_CHUNK_BYTES) -> bytes:
        with self._lock:
            if self._closed:
                return b""
            return self._file.read(size)

    async def aread_chunk(self, size: int = STREAM_CHUNK_BYTES) -> bytes:
        if self.is_rolled:
            return await anyio.to_thread.run_sync(self.read_chunk, size)
        return self.read_chunk(size)

    def close(self) -> None:
        with self._lock:
            if self._closed:
                return
            self._closed = True
            self._file.close()

    async def aclose(self) -> None:
        if self.is_rolled:
            await anyio.to_thread.run_sync(self.close)
        else:
            self.close()


def _read_response_meta(response: httpx.Response, *, discover: bool) -> tuple[str, bool, int, int]:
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
    return mime, html, limit, size


async def _read(response: httpx.Response, *, discover: bool) -> tuple[str, bytes]:
    mime, html, limit, size = _read_response_meta(response, discover=discover)
    probe = discover and not html
    validator = None if html else _ImageValidator(mime, probe=probe)
    body = bytearray()
    async for chunk in response.aiter_bytes(chunk_size=32 if probe else STREAM_CHUNK_BYTES):
        if len(body) + len(chunk) > limit:
            raise ValueError("Too large")
        if validator is not None:
            validator.feed(chunk)
        body.extend(chunk)
        if probe and (validator is None or validator.header_checked):
            break
    if not probe and size and size != len(body):
        raise ValueError("Incomplete content")
    if validator is not None:
        validator.finish()
    return mime, bytes(body)


async def _read_spooled(response: httpx.Response) -> SpooledImage:
    mime, _, limit, size = _read_response_meta(response, discover=False)
    validator = _ImageValidator(mime, probe=False)
    spooled: tempfile.SpooledTemporaryFile[bytes] = tempfile.SpooledTemporaryFile(
        max_size=SPOOL_MAX_MEMORY
    )
    try:
        async for chunk in response.aiter_bytes(chunk_size=STREAM_CHUNK_BYTES):
            if validator.total + len(chunk) > limit:
                raise ValueError("Too large")
            validator.feed(chunk)
            if validator.total > SPOOL_MAX_MEMORY or getattr(spooled, "_rolled", False):
                await anyio.to_thread.run_sync(spooled.write, chunk)
            else:
                spooled.write(chunk)
        if size and size != validator.total:
            raise ValueError("Incomplete content")
        validator.finish()
        if getattr(spooled, "_rolled", False):
            await anyio.to_thread.run_sync(spooled.seek, 0)
        else:
            spooled.seek(0)
        return SpooledImage(str(response.url), mime, validator.total, spooled)
    except BaseException:
        with anyio.CancelScope(shield=True):
            if getattr(spooled, "_rolled", False):
                await anyio.to_thread.run_sync(spooled.close)
            else:
                spooled.close()
        raise


async def fetch(url: str, *, discover: bool = False) -> tuple[str, str, bytes]:
    """Check each hop using the pinned transport. Don't read redirect bodies or replay cookies."""
    client = _get_client()
    with anyio.fail_after(25):
        for _ in range(6):
            ensure_allowed_url_static(url)
            async with client.stream("GET", url, follow_redirects=False) as response:
                if response.has_redirect_location:
                    url = urljoin(str(response.url), response.headers["location"])
                    continue
                mime, content = await _read(response, discover=discover)
                return str(response.url), mime, content
    raise ValueError("Too many redirects")


async def fetch_spooled(url: str) -> SpooledImage:
    """Download and validate a full image into a bounded SpooledTemporaryFile."""
    client = _get_client()
    with anyio.fail_after(25):
        for _ in range(6):
            ensure_allowed_url_static(url)
            async with client.stream("GET", url, follow_redirects=False) as response:
                if response.has_redirect_location:
                    url = urljoin(str(response.url), response.headers["location"])
                    continue
                return await _read_spooled(response)
    raise ValueError("Too many redirects")


async def discover_images(url: str) -> tuple[str, list[str]]:
    final, mime, content = await fetch(url, discover=True)
    if mime in EXTENSIONS:
        return "direct", [final]
    return await anyio.to_thread.run_sync(post_images, final, content)
