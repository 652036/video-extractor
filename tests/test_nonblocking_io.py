"""Offline regression tests for non-blocking route I/O and engine probe caches."""

from __future__ import annotations

import asyncio
import hashlib
from pathlib import Path
import sys
import threading
import time
from types import SimpleNamespace

import httpx
import pytest

from app.engines import douyin_browser, lux
import app.extract as extract_mod
from app.jobs import JobStore
import app.main as main_mod
import app.preview as preview_mod
from app.resources import SlidingWindowRateLimiter


SYNTHETIC_MP4 = b"\x00\x00\x00\x18ftypisom" + b"\x00" * 48
NETSCAPE_COOKIES = (
    "# Netscape HTTP Cookie File\n"
    ".example.com\tTRUE\t/\tFALSE\t2147483647\tsid\tval\n"
).encode("utf-8")


async def _measure_loop_lag(coro, *, interval: float = 0.005):
    """Run coro while a background heartbeat measures max event-loop stall (ms)."""
    max_lag_ms = 0.0
    ticks = 0
    done = False

    async def heartbeat():
        nonlocal max_lag_ms, ticks
        expected = time.perf_counter() + interval
        while not done:
            await asyncio.sleep(interval)
            now = time.perf_counter()
            lag_ms = max(0.0, (now - expected) * 1000.0)
            if lag_ms > max_lag_ms:
                max_lag_ms = lag_ms
            ticks += 1
            expected = now + interval

    hb = asyncio.create_task(heartbeat())
    try:
        result = await coro
    finally:
        done = True
        await hb
    return result, max_lag_ms, ticks


# ---------------------------------------------------------------------------
# 1. lux stat-fingerprint caching and security invalidation
# ---------------------------------------------------------------------------


def test_lux_probe_cache_avoids_rehash_and_invalidates_immediately(monkeypatch, tmp_path: Path):
    lux.clear_lux_cache()
    local_bin = tmp_path / lux.lux_bin_name()
    content = b"verified-lux-binary-payload"
    local_bin.write_bytes(content)
    if sys.platform != "win32":
        local_bin.chmod(0o755)

    expected_digest = hashlib.sha256(content).hexdigest()
    monkeypatch.setattr(lux, "lux_bin_path", lambda: local_bin)
    monkeypatch.setattr(lux, "LUX_BIN", local_bin)
    monkeypatch.setenv(lux.LUX_SHA256_ENV, expected_digest)

    hash_calls = 0
    orig_sha256 = lux.hashlib.sha256

    def counting_sha256(*args, **kwargs):
        nonlocal hash_calls
        hash_calls += 1
        return orig_sha256(*args, **kwargs)

    subproc_calls = []

    def fake_run(args, **_kwargs):
        subproc_calls.append(args)
        return SimpleNamespace(stdout="lux: version 0.24.1\n", stderr="", returncode=0)

    monkeypatch.setattr(lux.hashlib, "sha256", counting_sha256)
    monkeypatch.setattr(lux.subprocess, "run", fake_run)

    engine = lux.LuxEngine()

    # First probe hashes once and runs `lux -v` once.
    assert engine.available() is True
    assert engine.version() == "lux: version 0.24.1"
    assert hash_calls == 1
    assert len(subproc_calls) == 1

    # Second probe hits both readiness and version caches without hashing or spawning subprocess.
    assert engine.available() is True
    assert engine.version() == "lux: version 0.24.1"
    assert hash_calls == 1
    assert len(subproc_calls) == 1

    # Fail-fast guard: any further subprocess.run on invalid state must fail the test.
    def unexpected_run(*_args, **_kwargs):
        raise AssertionError("subprocess.run must not be called for invalid/unpinned lux")

    monkeypatch.setattr(lux.subprocess, "run", unexpected_run)

    # Unsetting VIDEO_EXTRACTOR_LUX_SHA256 invalidates immediately.
    monkeypatch.delenv(lux.LUX_SHA256_ENV, raising=False)
    assert engine.available() is False
    assert engine.version() == "missing"

    # Restoring env hits cache again (still same stat fingerprint).
    monkeypatch.setenv(lux.LUX_SHA256_ENV, expected_digest)
    assert engine.available() is True
    assert engine.version() == "lux: version 0.24.1"
    assert hash_calls == 1

    # Removing executable bit invalidates immediately on POSIX.
    if sys.platform != "win32":
        local_bin.chmod(0o644)
        assert engine.available() is False
        assert engine.version() == "missing"
        local_bin.chmod(0o755)

    # Modifying binary content invalidates immediately and rejects without subprocess.run.
    local_bin.write_bytes(b"tampered-lux-binary-payload-v2")
    assert engine.available() is False
    assert engine.version() == "missing"

    # Deleting binary invalidates immediately.
    local_bin.unlink()
    assert engine.available() is False
    assert engine.version() == "missing"


# ---------------------------------------------------------------------------
# 2. douyin_browser._browser_installed() TTL & env-keyed cache
# ---------------------------------------------------------------------------


def test_douyin_browser_probe_cache_ttl_env_and_clear(monkeypatch):
    douyin_browser.clear_browser_installed_cache()
    now = [100.0]
    probe_calls = 0
    probe_result = [True]

    def fake_probe() -> bool:
        nonlocal probe_calls
        probe_calls += 1
        return probe_result[0]

    monkeypatch.setattr(douyin_browser, "_probe_browser_installed", fake_probe)
    monkeypatch.setattr(douyin_browser.time, "monotonic", lambda: now[0])

    assert douyin_browser._browser_installed() is True
    assert douyin_browser._browser_installed() is True
    assert probe_calls == 1

    # Changing PLAYWRIGHT_BROWSERS_PATH invalidates cache immediately.
    probe_result[0] = False
    monkeypatch.setenv("PLAYWRIGHT_BROWSERS_PATH", "/tmp/custom-browsers-test")
    assert douyin_browser._browser_installed() is False
    assert probe_calls == 2

    # Changing PATH invalidates cache immediately.
    monkeypatch.setenv("PATH", "/usr/bin:/bin:/tmp/extra-bin")
    assert douyin_browser._browser_installed() is False
    assert probe_calls == 3

    # Changing LOCALAPPDATA invalidates cache immediately.
    monkeypatch.setenv("LOCALAPPDATA", "/tmp/localappdata-test")
    assert douyin_browser._browser_installed() is False
    assert probe_calls == 4

    # Advancing monotonic clock past TTL invalidates cache.
    probe_result[0] = True
    now[0] += douyin_browser._BROWSER_PROBE_TTL + 1.0
    assert douyin_browser._browser_installed() is True
    assert probe_calls == 5

    # Explicit clear helper invalidates cache.
    douyin_browser.clear_browser_installed_cache()
    assert douyin_browser._browser_installed() is True
    assert probe_calls == 6


# ---------------------------------------------------------------------------
# 3. Non-blocking FastAPI routes (worker thread & event-loop lag checks)
# ---------------------------------------------------------------------------


def test_health_and_engines_offload_blocking_probes(monkeypatch):
    async def scenario():
        loop_thread = threading.current_thread()
        probe_threads: list[threading.Thread] = []

        def slow_engines_status():
            probe_threads.append(threading.current_thread())
            time.sleep(0.06)
            return [{"name": "yt-dlp", "available": True, "version": "test"}]

        monkeypatch.setattr(main_mod, "engines_status", slow_engines_status)

        transport = httpx.ASGITransport(app=main_mod.app)
        async with httpx.AsyncClient(transport=transport, base_url="http://localhost") as client:
            health_resp, health_lag, health_ticks = await _measure_loop_lag(client.get("/api/health"))
            engines_resp, engines_lag, engines_ticks = await _measure_loop_lag(client.get("/api/engines"))

        assert health_resp.status_code == 200
        assert health_resp.json()["ok"] is True
        assert health_resp.json()["engines"] == [{"name": "yt-dlp", "available": True, "version": "test"}]
        assert engines_resp.status_code == 200
        assert engines_resp.json() == {"engines": [{"name": "yt-dlp", "available": True, "version": "test"}]}

        assert len(probe_threads) == 2
        assert all(t is not loop_thread for t in probe_threads)
        assert health_ticks >= 3 and health_lag < 40.0
        assert engines_ticks >= 3 and engines_lag < 40.0

    asyncio.run(scenario())


def test_parse_offloads_cookie_io_engine_availability_and_store_eviction(monkeypatch, tmp_path: Path):
    async def scenario():
        loop_thread = threading.current_thread()
        worker_threads: dict[str, threading.Thread] = {}

        monkeypatch.setattr(main_mod, "PARSE_RATE", SlidingWindowRateLimiter(limit=100, window=60.0))

        # Store with max_jobs=1 so the second job evicts the first and triggers file cleanup.
        store = JobStore(ttl=3600.0, max_jobs=1, download_dir=tmp_path, cookie_upload_dir=tmp_path)
        old_file = tmp_path / "evicted_old.mp4"
        old_file.write_bytes(SYNTHETIC_MP4)
        store.create(
            page_url="https://www.douyin.com/video/111",
            title="old",
            ext="mp4",
            filesize=len(SYNTHETIC_MP4),
            thumbnail=None,
            extractor="share-page",
            platform="douyin.com",
            direct_url="https://cdn.example.invalid/old.mp4",
            filepath=old_file,
        )
        orig_cleanup_jobs = store.cleanup_jobs

        def tracked_cleanup_jobs(jobs):
            worker_threads["store_evict"] = threading.current_thread()
            time.sleep(0.05)
            return orig_cleanup_jobs(jobs)

        monkeypatch.setattr(store, "cleanup_jobs", tracked_cleanup_jobs)
        monkeypatch.setattr(main_mod, "STORE", store)

        def slow_save_cookies(data: bytes) -> str:
            worker_threads["save_cookies"] = threading.current_thread()
            time.sleep(0.05)
            p = tmp_path / "uploaded_cookie.txt"
            p.write_bytes(data)
            return str(p)

        monkeypatch.setattr(main_mod, "save_uploaded_cookies", slow_save_cookies)

        class FakeEngine:
            name = "fake-engine"
            stage = 20

            def available(self) -> bool:
                worker_threads["engine_available"] = threading.current_thread()
                time.sleep(0.05)
                return True

            def matches(self, _url: str) -> bool:
                return True

        monkeypatch.setattr(extract_mod, "_ENGINES", [FakeEngine()])

        async def fake_run_engine(_engine, url: str, _timeout: float) -> dict:
            return {
                "ok": True,
                "title": "Demo",
                "ext": "mp4",
                "filesize": 123,
                "thumbnail": None,
                "extractor": "fake-engine",
                "platform": "douyin.com",
                "direct_url": "https://cdn.example.invalid/video.mp4",
                "page_url": url,
                "preview_available": False,
                "_url_policy_checked": True,
            }

        monkeypatch.setattr(extract_mod, "_run_engine", fake_run_engine)
        monkeypatch.setattr(extract_mod, "async_blocked_result_url", _always_none)

        transport = httpx.ASGITransport(app=main_mod.app)
        async with httpx.AsyncClient(transport=transport, base_url="http://localhost") as client:
            resp, lag_ms, ticks = await _measure_loop_lag(
                client.post(
                    "/api/parse",
                    data={"url": "https://www.douyin.com/video/222"},
                    files={"cookies_file": ("cookies.txt", NETSCAPE_COOKIES, "text/plain")},
                )
            )

        assert resp.status_code == 200
        assert resp.json()["ok"] is True
        assert not old_file.exists()
        assert set(worker_threads) == {"save_cookies", "engine_available", "store_evict"}
        assert all(t is not loop_thread for t in worker_threads.values())
        assert ticks >= 5 and lag_ms < 40.0

    asyncio.run(scenario())


async def _always_none(*_args, **_kwargs):
    return None


def test_download_prepare_download_and_preview_offload_fs_io(monkeypatch, tmp_path: Path):
    async def scenario():
        loop_thread = threading.current_thread()
        worker_threads: dict[str, threading.Thread] = {}

        for limiter in ("DOWNLOAD_RATE", "DOWNLOAD_PREPARE_RATE", "DOWNLOAD_MATERIALIZE_RATE"):
            monkeypatch.setattr(main_mod, limiter, SlidingWindowRateLimiter(limit=100, window=60.0))
        monkeypatch.setattr(preview_mod, "PREVIEW_RATE", SlidingWindowRateLimiter(limit=100, window=60.0))

        store = JobStore(ttl=3600.0, max_jobs=10, download_dir=tmp_path, cookie_upload_dir=tmp_path)
        video_path = tmp_path / "cached.mp4"
        video_path.write_bytes(SYNTHETIC_MP4)
        live_job = store.create(
            page_url="https://www.douyin.com/video/1234567890",
            title="Live",
            ext="mp4",
            filesize=len(SYNTHETIC_MP4),
            thumbnail=None,
            extractor="share-page",
            platform="douyin.com",
            direct_url="https://cdn.example.invalid/live.mp4",
            filepath=video_path,
        )

        # Expired jobs for /api/download/prepare, /api/download, and /api/preview.
        expired_jobs = []
        for idx in range(3):
            exp_file = tmp_path / f"expired_{idx}.mp4"
            exp_file.write_bytes(SYNTHETIC_MP4)
            j = store.create(
                page_url=f"https://www.douyin.com/video/999{idx}",
                title=f"Expired{idx}",
                ext="mp4",
                filesize=len(SYNTHETIC_MP4),
                thumbnail=None,
                extractor="share-page",
                platform="douyin.com",
                direct_url=f"https://cdn.example.invalid/exp{idx}.mp4",
                filepath=exp_file,
            )
            expired_jobs.append((j, exp_file))
        for j, _ in expired_jobs:
            j.created_at = time.time() - 7200.0

        orig_cleanup_jobs = store.cleanup_jobs
        cleanup_threads: list[threading.Thread] = []

        def tracked_cleanup_jobs(jobs):
            cleanup_threads.append(threading.current_thread())
            time.sleep(0.05)
            return orig_cleanup_jobs(jobs)

        monkeypatch.setattr(store, "cleanup_jobs", tracked_cleanup_jobs)
        monkeypatch.setattr(main_mod, "STORE", store)
        monkeypatch.setattr(preview_mod, "STORE", store)

        orig_cached = main_mod._cached_download_path

        def tracked_cached(item):
            worker_threads["cached_path"] = threading.current_thread()
            time.sleep(0.05)
            return orig_cached(item)

        monkeypatch.setattr(main_mod, "_cached_download_path", tracked_cached)

        transport = httpx.ASGITransport(app=main_mod.app)
        async with httpx.AsyncClient(transport=transport, base_url="http://localhost") as client:
            # 1. Live prepare & download offload _cached_download_path and path.stat.
            prep_resp, prep_lag, prep_ticks = await _measure_loop_lag(
                client.post("/api/download/prepare", json={"job": live_job.id})
            )
            dl_resp, dl_lag, dl_ticks = await _measure_loop_lag(
                client.get(f"/api/download?job={live_job.id}")
            )
            # 2. Expired jobs on prepare, download, and preview offload STORE eviction unlinks.
            exp_prep, exp_prep_lag, _ = await _measure_loop_lag(
                client.post("/api/download/prepare", json={"job": expired_jobs[0][0].id})
            )
            exp_dl, exp_dl_lag, _ = await _measure_loop_lag(
                client.get(f"/api/download?job={expired_jobs[1][0].id}")
            )
            exp_prev, exp_prev_lag, _ = await _measure_loop_lag(
                client.get(f"/api/preview?job={expired_jobs[2][0].id}")
            )

        assert prep_resp.status_code == 200
        assert prep_resp.json()["filesize"] == len(SYNTHETIC_MP4)
        assert dl_resp.status_code == 200
        assert dl_resp.content == SYNTHETIC_MP4
        assert exp_prep.status_code == 404
        assert exp_dl.status_code == 404
        assert exp_prev.status_code == 404
        for _, exp_file in expired_jobs:
            assert not exp_file.exists()

        assert worker_threads["cached_path"] is not loop_thread
        assert len(cleanup_threads) == 3
        assert all(t is not loop_thread for t in cleanup_threads)
        assert prep_ticks >= 2 and prep_lag < 40.0
        assert dl_ticks >= 2 and dl_lag < 40.0
        assert exp_prep_lag < 40.0 and exp_dl_lag < 40.0 and exp_prev_lag < 40.0

    asyncio.run(scenario())


def test_materialize_cancellation_shields_offloaded_cleanup(monkeypatch, tmp_path: Path):
    async def scenario():
        loop_thread = threading.current_thread()
        started = asyncio.Event()
        cleanup_finished = threading.Event()
        cleanup_thread: list[threading.Thread] = []

        monkeypatch.setattr(main_mod, "DOWNLOAD_MATERIALIZE_RATE", SlidingWindowRateLimiter(limit=100, window=60.0))

        store = JobStore(ttl=3600.0, max_jobs=10, download_dir=tmp_path, cookie_upload_dir=tmp_path)
        job = store.create(
            page_url="https://www.douyin.com/video/1234567890",
            title="CancelMe",
            ext="mp4",
            filesize=None,
            thumbnail=None,
            extractor="share-page",
            platform="douyin.com",
            direct_url="https://cdn.example.invalid/cancel.mp4",
        )

        async def blocking_run(*_args, **_kwargs):
            started.set()
            await asyncio.sleep(10.0)

        def slow_cleanup(item):
            assert item.id == job.id
            cleanup_thread.append(threading.current_thread())
            time.sleep(0.05)
            cleanup_finished.set()

        monkeypatch.setattr(main_mod.DOWNLOAD_PROCESS_WORK, "run", blocking_run)
        monkeypatch.setattr(main_mod, "cleanup_job_artifacts", slow_cleanup)

        task = asyncio.create_task(main_mod._materialize_download_item(job, "127.0.0.1"))
        await started.wait()

        async def cancel_and_await():
            task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await task

        _, lag_ms, ticks = await _measure_loop_lag(cancel_and_await())

        assert cleanup_finished.is_set()
        assert len(cleanup_thread) == 1
        assert cleanup_thread[0] is not loop_thread
        assert ticks >= 2 and lag_ms < 40.0

    asyncio.run(scenario())


def test_lifespan_close_and_index_offloaded(monkeypatch):
    async def scenario():
        loop_thread = threading.current_thread()
        close_threads: list[threading.Thread] = []

        orig_close = main_mod.STORE.close

        def tracked_close():
            close_threads.append(threading.current_thread())
            time.sleep(0.05)
            return orig_close()

        monkeypatch.setattr(main_mod.STORE, "close", tracked_close)

        async def run_lifespan():
            async with main_mod._lifespan(main_mod.app):
                transport = httpx.ASGITransport(app=main_mod.app)
                async with httpx.AsyncClient(transport=transport, base_url="http://localhost") as client:
                    resp = await client.get("/")
                    assert resp.status_code == 200

        _, lag_ms, _ = await _measure_loop_lag(run_lifespan())
        assert len(close_threads) == 1
        assert close_threads[0] is not loop_thread
        assert lag_ms < 40.0

    asyncio.run(scenario())


@pytest.mark.parametrize("changed_at", [2, 3, 4])
def test_lux_rejects_unstable_verification_metadata(monkeypatch, tmp_path, changed_at):
    path = tmp_path / lux.lux_bin_name()
    path.write_bytes(b"fixture")
    path.chmod(0o700)
    monkeypatch.setenv(lux.LUX_SHA256_ENV, hashlib.sha256(b"fixture").hexdigest())
    lux.clear_lux_cache()
    stat_key = lux._lux_stat_key
    calls = 0

    def unstable(st):
        nonlocal calls
        calls += 1
        key = stat_key(st)
        return (*key[:-1], key[-1] + 1) if calls == changed_at else key

    monkeypatch.setattr(lux, "_lux_stat_key", unstable)
    assert lux._lux_verified_fingerprint(path) is None
    assert not lux._LUX_READY_CACHE
    assert lux._lux_ready(path)


def test_audio_preview_offloads_cookie_jar_and_reuses_shared_client(monkeypatch, tmp_path: Path, mock_public_dns):
    # MockTransport still runs the URL policy hook. Resolve its example host locally
    # so this event-loop test never depends on the machine's DNS or resolver timeout.
    from app.network import policy_async_client
    from app.resources import CapacityLimiter

    mp3_payload = b"ID3\x04\x00\x00\x00\x00\x00\x00" + b"\x00" * 64
    cookie_path = tmp_path / "audio_cookies.txt"
    cookie_path.write_bytes(NETSCAPE_COOKIES)

    async def scenario():
        loop_thread = threading.current_thread()
        cookie_calls: list[tuple[threading.Thread, str | None]] = []
        clients: list[httpx.AsyncClient] = []

        store = JobStore(ttl=3600.0, max_jobs=10, download_dir=tmp_path, cookie_upload_dir=tmp_path)
        monkeypatch.setattr(main_mod, "_AUDIO_JOBS", store)
        monkeypatch.setattr(main_mod, "PREVIEW_RATE", SlidingWindowRateLimiter(limit=100, window=60.0))
        monkeypatch.setattr(main_mod, "PREVIEW_ADMISSION", CapacityLimiter(4))
        monkeypatch.setattr(main_mod, "ensure_allowed_url", lambda _url: None)
        monkeypatch.setattr(preview_mod, "_CLIENT", None)

        orig_cookie_jar = main_mod.httpx_cookie_jar

        def tracked_cookie_jar(opts=None, *args, **kwargs):
            cookiefile = opts.cookiefile if opts is not None else None
            cookie_calls.append((threading.current_thread(), cookiefile))
            if cookiefile:
                time.sleep(0.05)
            return orig_cookie_jar(opts, *args, **kwargs)

        monkeypatch.setattr(main_mod, "httpx_cookie_jar", tracked_cookie_jar)

        def handler(_req: httpx.Request) -> httpx.Response:
            return httpx.Response(
                206,
                headers={
                    "Content-Type": "audio/mpeg",
                    "Content-Range": f"bytes 0-{len(mp3_payload) - 1}/{len(mp3_payload)}",
                    "Content-Length": str(len(mp3_payload)),
                },
                content=mp3_payload,
            )

        def new_client(**kwargs):
            client = policy_async_client(transport=httpx.MockTransport(handler), **kwargs)
            clients.append(client)
            return client

        monkeypatch.setattr(preview_mod, "policy_async_client", new_client)

        auth_job = store.create(
            page_url="https://www.example.com/audio/1",
            title="Auth Audio",
            ext="mp3",
            filesize=len(mp3_payload),
            thumbnail=None,
            extractor="direct-audio",
            platform="example.com",
            direct_url="https://cdn.example.com/auth.mp3",
            extra={
                "source_ext": "mp3",
                "audio_only": True,
                "preview_available": True,
                "cookiefile": str(cookie_path),
                "http_headers": {},
            },
        )
        anon_job = store.create(
            page_url="https://www.example.com/audio/2",
            title="Anon Audio",
            ext="mp3",
            filesize=len(mp3_payload),
            thumbnail=None,
            extractor="direct-audio",
            platform="example.com",
            direct_url="https://cdn.example.com/anon.mp3",
            extra={
                "source_ext": "mp3",
                "audio_only": True,
                "preview_available": True,
                "http_headers": {},
            },
        )

        transport = httpx.ASGITransport(app=main_mod.app)
        try:
            async with httpx.AsyncClient(transport=transport, base_url="http://localhost") as client:
                resp1, lag1, ticks1 = await _measure_loop_lag(
                    client.get(f"/api/audio/preview?job={auth_job.id}", headers={"Range": "bytes=0-31"})
                )
                resp2, lag2, ticks2 = await _measure_loop_lag(
                    client.get(f"/api/audio/preview?job={auth_job.id}", headers={"Range": "bytes=32-63"})
                )
                anon_resp = await client.get(f"/api/audio/preview?job={anon_job.id}", headers={"Range": "bytes=0-31"})

            assert resp1.status_code == 206 and resp1.content == mp3_payload
            assert resp2.status_code == 206 and resp2.content == mp3_payload
            assert anon_resp.status_code == 206 and anon_resp.content == mp3_payload

            assert len(clients) == 1
            assert not clients[0].is_closed
            assert len(cookie_calls) == 3
            assert cookie_calls[0][0] is not loop_thread and cookie_calls[0][1] == str(cookie_path)
            assert cookie_calls[1][0] is not loop_thread and cookie_calls[1][1] == str(cookie_path)
            assert cookie_calls[2][0] is loop_thread and cookie_calls[2][1] is None
            assert ticks1 >= 2 and lag1 < 40.0
            assert ticks2 >= 2 and lag2 < 40.0
        finally:
            await preview_mod.close_client()

    asyncio.run(scenario())
