"""Bounded media-prefix recognition. This never certifies full playback or content identity."""

from __future__ import annotations

import re


def media_kind(prefix: bytes, content_type: str = "") -> str | None:
    mime = content_type.split(";", 1)[0].strip().lower()
    if "html" in mime or "json" in mime or mime.startswith("audio/"):
        return None
    text = prefix.decode("utf-8", errors="replace").lstrip("\ufeff \t\r\n")
    if text.startswith("#EXTM3U"):
        return "hls"
    if re.match(r"^(?:<\?xml[^>]*>\s*)?<(?:[\w]+:)?MPD(?:\s|>)", text):
        return "dash"
    if text.startswith(("<", "{", "[")):
        return None
    if len(prefix) >= 12 and prefix[4:8] == b"ftyp":
        size = int.from_bytes(prefix[:4], "big")
        if size >= 8 or (size == 1 and len(prefix) >= 16):
            return "mp4"
    if prefix.startswith(b"\x1aE\xdf\xa3"):
        return "webm"
    if prefix.startswith(b"FLV"):
        return "flv"
    if prefix.startswith(b"OggS"):
        return "ogg"
    return None


def parse_content_range(raw: str | None) -> tuple[int, int, int | None] | None:
    """Parse 'bytes <start>-<end>/<total>' into (start, end, total), or None if invalid."""
    if not raw or not raw.isascii():
        return None
    text = raw.strip()
    if not text.lower().startswith("bytes "):
        return None
    spec = text[6:].strip()
    if "/" not in spec:
        return None
    range_part, total_part = (part.strip() for part in spec.split("/", 1))
    if "-" not in range_part or (total_part != "*" and not total_part.isdigit()):
        return None
    start_part, end_part = (part.strip() for part in range_part.split("-", 1))
    if not start_part.isdigit() or not end_part.isdigit():
        return None
    try:
        start, end = int(start_part), int(end_part)
        total = None if total_part == "*" else int(total_part)
    except ValueError:
        return None
    if start > end or (total is not None and end >= total):
        return None
    return start, end, total
