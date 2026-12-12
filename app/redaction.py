"""Shared redaction helpers for API error responses and server logs."""

from __future__ import annotations

import re
from typing import Any
from urllib.parse import urlsplit, urlunsplit

REDACTED = "[REDACTED]"
REDACTED_PATH = "[REDACTED_PATH]"

_URL_RE = re.compile(r"(?i)\b(?:https?|wss?|ftp)://[^\s\"'<>\)\}]+")
_TRAILING_PUNCT_RE = re.compile(r"[,.;:]+$")

_AUTH_HEADER_RE = re.compile(
    r"(?i)\b(authorization|proxy-authorization)\s*([:=])\s*"
    r"(?:(?:bearer|basic|token|digest)\s+)?[^\s,;\"'\}\]]+"
)
_SENSITIVE_HEADER_RE = re.compile(
    r"(?i)\b(cookie|set-cookie|x-api-key|x-auth-token|api-key)\s*([:=])\s*[^\r\n]+"
)
_SENSITIVE_KV_RE = re.compile(
    r"(?i)\b(access_token|refresh_token|id_token|sessionid|session_id|"
    r"ttwid|csrftoken|secret|password|passwd|api_key)\s*([:=])\s*[^\s&;,\"'\}\]]+"
)

_WINDOWS_PATH_RE = re.compile(
    r"(?i)(?<![A-Za-z0-9._:/\\-])[a-z]:(?:\\[^\s\"'<>\]\)\},;:]+|(?:/[^\s\"'<>\]\)\},;:]+)+)"
)
_HOME_PATH_RE = re.compile(r"(?<![A-Za-z0-9._:/-])~(?:/[^\s\"'<>\]\)\},;:]+)+")
_UNIX_PATH_RE = re.compile(
    r"(?<![A-Za-z0-9._:/-])/(?:[^\s/\"'<>\]\)\},;:]+/)+[^\s/\"'<>\]\)\},;:]*"
)


def redact_url(url: str | None) -> str:
    """Strip query strings, fragments, and userinfo from a URL (`scheme://host[:port]/path`)."""
    if not url:
        return ""
    raw = str(url).strip()
    if not raw:
        return ""
    try:
        parts = urlsplit(raw)
    except ValueError:
        return REDACTED
    if not parts.scheme or not parts.netloc:
        return raw.split("?", 1)[0].split("#", 1)[0]

    try:
        host = parts.hostname or ""
        port = parts.port
        if ":" in host and not host.startswith("["):
            host = f"[{host}]"
        netloc = f"{host}:{port}" if port is not None else host
    except ValueError:
        netloc = parts.netloc.rsplit("@", 1)[-1]

    if not netloc:
        netloc = parts.netloc.rsplit("@", 1)[-1]

    return urlunsplit((parts.scheme, netloc, parts.path or "", "", ""))


def _replace_url(match: re.Match[str]) -> str:
    token = match.group(0)
    punct = _TRAILING_PUNCT_RE.search(token)
    if punct:
        core = token[: punct.start()]
        suffix = punct.group(0)
    else:
        core = token
        suffix = ""
    return redact_url(core) + suffix


def redact_text(text: Any, *, max_len: int | None = None) -> str:
    """Redact URLs (query/fragment/userinfo), secrets/cookies, and local filesystem paths."""
    if text is None:
        return ""
    value = str(text)
    if not value:
        return ""

    value = _URL_RE.sub(_replace_url, value)
    value = _AUTH_HEADER_RE.sub(rf"\1\2 {REDACTED}", value)
    value = _SENSITIVE_KV_RE.sub(rf"\1\2{REDACTED}", value)
    value = _WINDOWS_PATH_RE.sub(REDACTED_PATH, value)
    value = _HOME_PATH_RE.sub(REDACTED_PATH, value)
    value = _UNIX_PATH_RE.sub(REDACTED_PATH, value)

    def redact_header(match: re.Match[str]) -> str:
        marker = f" {REDACTED_PATH}" if REDACTED_PATH in match.group() else ""
        return f"{match[1]}{match[2]} {REDACTED}{marker}"

    value = _SENSITIVE_HEADER_RE.sub(redact_header, value)

    if max_len is not None and max_len >= 0:
        return value[:max_len]
    return value


def redact_exception(exc: BaseException) -> str:
    """Return a safe exception identifier without raw exception text."""
    return type(exc).__name__
