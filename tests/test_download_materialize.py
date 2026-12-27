"""Offline unit tests for materialize() progressive yt-dlp direct HTTP routing."""

from __future__ import annotations

import os
from pathlib import Path

import httpx
import pytest
import yt_dlp

from app import download
from app.cookies import CookieOpts, cookie_scope
from app.engines.ytdlp import YtDlpEngine
from app.jobs import Job, JobStore
from app.network import policy_client


pytestmark = pytest.mark.usefixtures("mock_public_dns")

SYNTHETIC_MP4 = b"\x00\x00\x00\x18ftypisom" + b"\x00" * 64


@pytest.fixture
def isolated_downloads(tmp_path: Path, monkeypatch) -> Path:
    dl_dir = tmp_path / "downloads"
    dl_dir.mkdir()
    monkeypatch.setattr(download, "DOWNLOAD_DIR", dl_dir)
    monkeypatch.setattr(download, "STORE", JobStore(download_dir=dl_dir))
    return dl_dir


def _make_ytdlp_job(
    *,
    job_id: str = "prog1234567890ab",
    direct_url: str | None = "https://cdn.media.test/video.mp4",
    needs_merge: bool = False,
    extra: dict | None = None,
) -> Job:
    return Job(
        id=job_id,
        page_url="https://www.youtube.com/watch?v=dQw4w9WgXcQ",
        title="progressive_sample",
        ext="mp4",
        filesize=len(SYNTHETIC_MP4),
        thumbnail=None,
        extractor="yt-dlp",
        platform="YouTube",
        direct_url=direct_url,
        needs_merge=needs_merge,
        extra=dict(extra or {}),
    )


def test_progressive_ytdlp_uses_direct_http_with_full_storage_headroom(
    isolated_downloads: Path, monkeypatch
):
    # Storage cap is large enough for full available headroom, but available // 2
    # would be strictly smaller than SYNTHETIC_MP4.
    monkeypatch.setattr(download, "MAX_STORAGE_BYTES", len(SYNTHETIC_MP4) + 16)
    monkeypatch.setattr(download, "MAX_DOWNLOAD_BYTES", len(SYNTHETIC_MP4) + 16)

    seen_requests: list[httpx.Request] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen_requests.append(request)
        return httpx.Response(
            200,
            headers={
                "content-type": "video/mp4",
                "content-length": str(len(SYNTHETIC_MP4)),
            },
            content=SYNTHETIC_MP4,
        )

    monkeypatch.setattr(
        download,
        "policy_client",
        lambda **kwargs: policy_client(transport=httpx.MockTransport(handler), **kwargs),
    )

    def unexpected_ytdlp(*_args, **_kwargs):
        raise AssertionError("YtDlpEngine.download_to should not be called on progressive hit")

    def unexpected_extract_info(*_args, **_kwargs):
        raise AssertionError("YoutubeDL.extract_info should not be called on progressive hit")

    monkeypatch.setattr(YtDlpEngine, "download_to", unexpected_ytdlp)
    monkeypatch.setattr(yt_dlp.YoutubeDL, "extract_info", unexpected_extract_info)

    job = _make_ytdlp_job(extra={"http_headers": {"Referer": "https://www.youtube.com/watch?v=dQw4w9WgXcQ"}})
    out = download.materialize(job)

    assert out.is_file()
    assert out.parent == isolated_downloads
    assert out.read_bytes() == SYNTHETIC_MP4
    assert len(seen_requests) == 1
    assert str(seen_requests[0].url) == "https://cdn.media.test/video.mp4"
    assert seen_requests[0].headers.get("referer") == "https://www.youtube.com/watch?v=dQw4w9WgXcQ"


@pytest.mark.parametrize("status_code", [403, 410])
def test_expired_signed_url_falls_back_to_ytdlp_with_half_storage_cap(
    isolated_downloads: Path, monkeypatch, status_code: int
):
    storage_cap = 10_000
    monkeypatch.setattr(download, "MAX_STORAGE_BYTES", storage_cap)
    monkeypatch.setattr(download, "MAX_DOWNLOAD_BYTES", storage_cap)

    http_calls = 0

    def handler(_request: httpx.Request) -> httpx.Response:
        nonlocal http_calls
        http_calls += 1
        return httpx.Response(status_code, content=b"expired")

    monkeypatch.setattr(
        download,
        "policy_client",
        lambda **kwargs: policy_client(transport=httpx.MockTransport(handler), **kwargs),
    )

    fallback_calls: list[dict] = []

    def fake_download_to(self, url: str, outtmpl: str, *, max_bytes: int, max_seconds: float) -> str:
        fallback_calls.append({"url": url, "max_bytes": max_bytes, "max_seconds": max_seconds})
        target = isolated_downloads / "fallback_result.mp4"
        target.write_bytes(SYNTHETIC_MP4)
        return str(target)

    monkeypatch.setattr(YtDlpEngine, "download_to", fake_download_to)

    job = _make_ytdlp_job()
    out = download.materialize(job)

    assert http_calls == 1
    assert len(fallback_calls) == 1
    assert fallback_calls[0]["max_bytes"] == storage_cap // 2
    assert out == isolated_downloads / "fallback_result.mp4"
    assert out.read_bytes() == SYNTHETIC_MP4


@pytest.mark.parametrize("exc_cls", [download.DownloadLimitExceeded, download.DownloadTimedOut])
def test_limit_and_timeout_errors_propagate_without_ytdlp_fallback(
    isolated_downloads: Path, monkeypatch, exc_cls: type[Exception]
):
    def failing_http_download(*_args, **_kwargs):
        raise exc_cls("simulated fatal download error")

    def unexpected_ytdlp(*_args, **_kwargs):
        raise AssertionError("YtDlpEngine.download_to must not run after limit/timeout")

    monkeypatch.setattr(download, "_http_download", failing_http_download)
    monkeypatch.setattr(YtDlpEngine, "download_to", unexpected_ytdlp)

    job = _make_ytdlp_job()
    with pytest.raises(exc_cls, match="simulated fatal download error"):
        download.materialize(job)


@pytest.mark.parametrize("source", ["context", "job_extra"])
def test_cookies_from_browser_bypasses_direct_http(
    isolated_downloads: Path, monkeypatch, source: str
):
    def unexpected_http_download(*_args, **_kwargs):
        raise AssertionError("_http_download must be bypassed when cookies_from_browser is set")

    fallback_calls: list[str] = []

    def fake_download_to(self, url: str, outtmpl: str, *, max_bytes: int, max_seconds: float) -> str:
        fallback_calls.append(url)
        target = isolated_downloads / "browser_cookie_result.mp4"
        target.write_bytes(SYNTHETIC_MP4)
        return str(target)

    monkeypatch.setattr(download, "_http_download", unexpected_http_download)
    monkeypatch.setattr(YtDlpEngine, "download_to", fake_download_to)

    if source == "context":
        job = _make_ytdlp_job()
        with cookie_scope(CookieOpts(cookies_from_browser="chrome")):
            out = download.materialize(job)
    else:
        job = _make_ytdlp_job(extra={"cookies_from_browser": "chrome"})
        with cookie_scope(CookieOpts()):
            out = download.materialize(job)

    assert len(fallback_calls) == 1
    assert out == isolated_downloads / "browser_cookie_result.mp4"


@pytest.mark.parametrize(
    ("direct_url", "needs_merge"),
    [
        ("https://cdn.media.test/video.mp4", True),
        ("https://cdn.media.test/master.m3u8", False),
        ("https://cdn.media.test/manifest.mpd", False),
        ("https://cdn.media.test/manifest.MPD?token=abc", False),
    ],
)
def test_merge_hls_and_mpd_bypass_direct_http(
    isolated_downloads: Path, monkeypatch, direct_url: str, needs_merge: bool
):
    def unexpected_http_download(*_args, **_kwargs):
        raise AssertionError("_http_download must be bypassed for merge/HLS/MPD jobs")

    fallback_calls: list[str] = []

    def fake_download_to(self, url: str, outtmpl: str, *, max_bytes: int, max_seconds: float) -> str:
        fallback_calls.append(url)
        target = isolated_downloads / "bypass_result.mp4"
        target.write_bytes(SYNTHETIC_MP4)
        return str(target)

    monkeypatch.setattr(download, "_http_download", unexpected_http_download)
    monkeypatch.setattr(YtDlpEngine, "download_to", fake_download_to)

    job = _make_ytdlp_job(direct_url=direct_url, needs_merge=needs_merge)
    out = download.materialize(job)

    assert len(fallback_calls) == 1
    assert out == isolated_downloads / "bypass_result.mp4"


@pytest.mark.parametrize(
    "bad_url",
    [
        "ftp://cdn.media.test/video.mp4",
        "rtmp://cdn.media.test/live/stream",
        "httpx://cdn.media.test/video.mp4",
        "http:///no-host.mp4",
        "https://cdn.media.test/dash/stream.mpd?sig=1",
    ],
)
def test_can_direct_http_download_rejects_non_http_and_mpd(bad_url: str):
    job = _make_ytdlp_job(direct_url=bad_url, needs_merge=False)
    with cookie_scope(CookieOpts()):
        assert download._can_direct_http_download(job, "yt-dlp") is False


def test_progressive_ytdlp_forwards_scoped_netscape_cookiefile(
    isolated_downloads: Path, tmp_path: Path, monkeypatch
):
    cookie_file = tmp_path / "netscape-cookies.txt"
    cookie_file.write_text(
        "# Netscape HTTP Cookie File\n"
        ".media.test\tTRUE\t/\tTRUE\t4102444800\tsid\tfake-scoped\n"
        "media.test\tFALSE\t/private\tTRUE\t4102444800\tpriv\tfake-private\n"
        ".other.test\tTRUE\t/\tFALSE\t4102444800\tother\tfake-other\n",
        encoding="utf-8",
    )

    seen_cookies: list[tuple[str, set[str]]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        raw = request.headers.get("cookie", "")
        cookie_set = set(raw.split("; ")) if raw else set()
        seen_cookies.append((str(request.url), cookie_set))
        if len(seen_cookies) == 1:
            return httpx.Response(302, headers={"Location": "https://unrelated.test/final.mp4"})
        return httpx.Response(200, headers={"content-type": "video/mp4"}, content=SYNTHETIC_MP4)

    monkeypatch.setattr(
        download,
        "policy_client",
        lambda **kwargs: policy_client(transport=httpx.MockTransport(handler), **kwargs),
    )

    def unexpected_ytdlp(*_args, **_kwargs):
        raise AssertionError("YtDlpEngine.download_to should not be called when cookiefile direct HTTP succeeds")

    monkeypatch.setattr(YtDlpEngine, "download_to", unexpected_ytdlp)

    job = _make_ytdlp_job(
        direct_url="https://media.test/private/video.mp4",
        extra={"http_headers": {"Cookie": "unscoped=fake-header"}},
    )
    with cookie_scope(CookieOpts(cookiefile=str(cookie_file))):
        out = download.materialize(job)

    assert out.is_file()
    assert out.read_bytes() == SYNTHETIC_MP4
    assert seen_cookies == [
        ("https://media.test/private/video.mp4", {"sid=fake-scoped", "priv=fake-private"}),
        ("https://unrelated.test/final.mp4", set()),
    ]


def test_storage_bytes_nested_subdirs_and_gitkeep_exclusion(isolated_downloads: Path):
    (isolated_downloads / ".gitkeep").write_bytes(b"root-keep")
    (isolated_downloads / "root.mp4").write_bytes(b"a" * 120)

    nested = isolated_downloads / "sub" / "deep"
    nested.mkdir(parents=True)
    (nested / ".gitkeep").write_bytes(b"nested-keep")
    (nested / "clip.mp4").write_bytes(b"b" * 340)
    (isolated_downloads / "sub" / "part.bin").write_bytes(b"c" * 40)

    assert download._storage_bytes() == 120 + 340 + 40


def test_storage_bytes_missing_download_dir_returns_zero(tmp_path: Path, monkeypatch):
    missing = tmp_path / "does_not_exist"
    monkeypatch.setattr(download, "DOWNLOAD_DIR", missing)

    assert download._storage_bytes() == 0


def test_storage_bytes_ignores_symlinks_and_symlink_loops(
    isolated_downloads: Path, tmp_path: Path
):
    outside_dir = tmp_path / "outside"
    outside_dir.mkdir()
    outside_file = outside_dir / "secret.bin"
    outside_file.write_bytes(b"x" * 500)
    (outside_dir / "nested.bin").write_bytes(b"y" * 700)

    real_file = isolated_downloads / "counted.mp4"
    real_file.write_bytes(b"z" * 128)

    (isolated_downloads / "link_to_outside_file.mp4").symlink_to(outside_file)
    (isolated_downloads / "link_to_outside_dir").symlink_to(outside_dir, target_is_directory=True)
    (isolated_downloads / "loop_to_root").symlink_to(isolated_downloads, target_is_directory=True)

    assert download._storage_bytes() == 128


def test_storage_bytes_skips_vanished_entry_on_oserror(
    isolated_downloads: Path, monkeypatch
):
    (isolated_downloads / "keep.mp4").write_bytes(b"k" * 200)
    (isolated_downloads / "vanish.mp4").write_bytes(b"v" * 300)

    real_scandir = os.scandir

    class _FlakyEntry:
        def __init__(self, wrapped):
            self._wrapped = wrapped
            self.name = wrapped.name
            self.path = wrapped.path

        def is_dir(self, *, follow_symlinks: bool = True) -> bool:
            return self._wrapped.is_dir(follow_symlinks=follow_symlinks)

        def is_file(self, *, follow_symlinks: bool = True) -> bool:
            return self._wrapped.is_file(follow_symlinks=follow_symlinks)

        def stat(self, *, follow_symlinks: bool = True):
            if self.name == "vanish.mp4":
                raise FileNotFoundError("simulated concurrent deletion")
            return self._wrapped.stat(follow_symlinks=follow_symlinks)

    class _FlakyScanDir:
        def __init__(self, path):
            self._cm = real_scandir(path)

        def __enter__(self):
            return [_FlakyEntry(entry) for entry in self._cm.__enter__()]

        def __exit__(self, exc_type, exc, tb):
            return self._cm.__exit__(exc_type, exc, tb)

    monkeypatch.setattr(download.os, "scandir", lambda p: _FlakyScanDir(p))

    assert download._storage_bytes() == 200


def test_storage_bytes_uses_scandir_and_avoids_rglob(
    isolated_downloads: Path, monkeypatch
):
    sub = isolated_downloads / "nested"
    sub.mkdir()
    (sub / "sample.mp4").write_bytes(b"m" * 64)

    def forbidden_rglob(*_args, **_kwargs):
        raise AssertionError("Path.rglob must not be called by _storage_bytes()")

    scandir_paths: list[str] = []
    real_scandir = os.scandir

    def tracking_scandir(path):
        scandir_paths.append(str(path))
        return real_scandir(path)

    monkeypatch.setattr(Path, "rglob", forbidden_rglob)
    monkeypatch.setattr(download.os, "scandir", tracking_scandir)

    assert download._storage_bytes() == 64
    assert len(scandir_paths) == 2


@pytest.mark.parametrize(
    ("direct_url", "needs_merge"),
    [
        (None, False),
        ("https://cdn.media.test/video.mp4", True),
    ],
)
def test_materialize_ytdlp_only_scans_storage_twice(
    isolated_downloads: Path, monkeypatch, direct_url: str | None, needs_merge: bool
):
    storage_cap = 10_000
    existing_bytes = 1_000
    (isolated_downloads / "existing.mp4").write_bytes(b"e" * existing_bytes)
    monkeypatch.setattr(download, "MAX_STORAGE_BYTES", storage_cap)
    monkeypatch.setattr(download, "MAX_DOWNLOAD_BYTES", storage_cap)

    scan_calls = 0
    real_storage_bytes = download._storage_bytes

    def counting_storage_bytes() -> int:
        nonlocal scan_calls
        scan_calls += 1
        return real_storage_bytes()

    seen_limits: list[int] = []

    def fake_download_to(self, url: str, outtmpl: str, *, max_bytes: int, max_seconds: float) -> str:
        seen_limits.append(max_bytes)
        target = isolated_downloads / "ytdlp_only.mp4"
        target.write_bytes(SYNTHETIC_MP4)
        return str(target)

    monkeypatch.setattr(download, "_storage_bytes", counting_storage_bytes)
    monkeypatch.setattr(YtDlpEngine, "download_to", fake_download_to)

    job = _make_ytdlp_job(direct_url=direct_url, needs_merge=needs_merge)
    out = download.materialize(job)

    assert out == isolated_downloads / "ytdlp_only.mp4"
    assert seen_limits == [(storage_cap - existing_bytes) // 2]
    assert scan_calls == 2


def test_materialize_http_fallback_rescans_storage_before_ytdlp(
    isolated_downloads: Path, monkeypatch
):
    storage_cap = 10_000
    monkeypatch.setattr(download, "MAX_STORAGE_BYTES", storage_cap)
    monkeypatch.setattr(download, "MAX_DOWNLOAD_BYTES", storage_cap)

    scan_calls = 0
    real_storage_bytes = download._storage_bytes

    def counting_storage_bytes() -> int:
        nonlocal scan_calls
        scan_calls += 1
        return real_storage_bytes()

    def failing_http_download(*_args, **_kwargs):
        return None

    def fake_download_to(self, url: str, outtmpl: str, *, max_bytes: int, max_seconds: float) -> str:
        target = isolated_downloads / "fallback_rescan.mp4"
        target.write_bytes(SYNTHETIC_MP4)
        return str(target)

    monkeypatch.setattr(download, "_storage_bytes", counting_storage_bytes)
    monkeypatch.setattr(download, "_http_download", failing_http_download)
    monkeypatch.setattr(YtDlpEngine, "download_to", fake_download_to)

    job = _make_ytdlp_job()
    out = download.materialize(job)

    assert out == isolated_downloads / "fallback_rescan.mp4"
    assert scan_calls == 3
