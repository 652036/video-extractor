"""Dual-layer offline failover test suite for multi-engine extraction.

Layer 1: Fast in-process async failover tests covering engine errors, timeouts,
empty/malformed results, media validation failures, concurrent winners,
all-engine failure, stage ordering, availability probe isolation, and user
cancellation with zero lingering asyncio tasks.

Layer 2: Real ProcessWork integration tests exercising `_run_engine`,
`EXTRACT_PROCESS_WORK`, and `BROWSER_ADMISSION` with picklable engines to
verify zero leaked child processes and zero leaked admission slots.
"""

from __future__ import annotations

import asyncio
import multiprocessing
import os
import time
from typing import Any, Callable

import pytest

from app import extract
from app.resources import CapacityLimiter, ProcessWork


NON_CN_URL = "https://vimeo.com/1084537"
CN_DETAIL_URL = "https://www.douyin.com/video/7300000000000000001"
CN_SHORT_URL = "https://v.douyin.com/ABC123/"


def _assert_no_pending_tasks() -> None:
    current = asyncio.current_task()
    others = [t for t in asyncio.all_tasks() if t is not current and not t.done()]
    assert others == [], f"Unexpected pending asyncio tasks: {others}"


def _assert_no_leaked_children(baseline_pids: set[int]) -> None:
    active = {child.pid for child in multiprocessing.active_children()}
    leaked = active - baseline_pids
    assert not leaked, f"Leaked child process PIDs: {leaked}"


class _AsyncFakeEngine:
    """Reusable deterministic fake engine for Layer 1 async failover tests."""

    def __init__(
        self,
        name: str,
        *,
        stage: int = extract.CORE_STAGE,
        result: Any = None,
        available: bool | Callable[[], bool] = True,
        matches: Callable[[str], bool] | None = None,
        raise_exc: BaseException | None = None,
        wait_event: asyncio.Event | None = None,
        hang: bool = False,
        started_event: asyncio.Event | None = None,
        use_worker_validation: bool = False,
    ) -> None:
        self.name = name
        self.stage = stage
        self._result = result
        self._available = available
        self._matches = matches
        self.raise_exc = raise_exc
        self.wait_event = wait_event
        self.hang = hang
        self.started_event = started_event
        self.use_worker_validation = use_worker_validation

    def available(self) -> bool:
        if callable(self._available):
            return bool(self._available())
        return bool(self._available)

    def matches(self, url: str) -> bool:
        if self._matches is not None:
            return bool(self._matches(url))
        return True

    def extract(self, _url: str) -> Any:
        if self.raise_exc is not None:
            raise self.raise_exc
        if isinstance(self._result, dict):
            return dict(self._result)
        return self._result


def _patch_async_orchestration(
    monkeypatch: pytest.MonkeyPatch,
    engines: list[_AsyncFakeEngine],
    *,
    expand_fn: Callable[[str], str] | None = None,
) -> dict[str, list]:
    """Patch extract orchestration for deterministic offline async execution."""
    trace: dict[str, list] = {
        "started": [],
        "finished": [],
        "cancelled": [],
        "timeouts": [],
    }

    async def fake_expand(url: str) -> str:
        return expand_fn(url) if expand_fn else url

    async def fake_run(engine: _AsyncFakeEngine, url: str, timeout: float):
        trace["started"].append((engine.name, url))
        trace["timeouts"].append((engine.name, timeout))
        if engine.started_event is not None:
            engine.started_event.set()
        try:
            if engine.hang:
                await asyncio.wait_for(asyncio.Event().wait(), timeout=timeout)
            elif engine.wait_event is not None:
                await asyncio.wait_for(engine.wait_event.wait(), timeout=timeout)
            if engine.use_worker_validation:
                res = extract._extract_in_worker(engine, url)
            else:
                res = engine.extract(url)
            trace["finished"].append(engine.name)
            return res
        except asyncio.CancelledError:
            trace["cancelled"].append(engine.name)
            raise

    monkeypatch.setattr(extract, "get_engines", lambda: engines)
    monkeypatch.setattr(extract, "_expand_share", fake_expand)
    monkeypatch.setattr(extract, "_run_engine", fake_run)
    return trace


# ---------------------------------------------------------------------------
# Layer 1: Fast in-process async failover tests
# ---------------------------------------------------------------------------


@pytest.mark.usefixtures("mock_public_dns")
def test_async_engine_exception_and_error_dict_failover(monkeypatch):
    engines = [
        _AsyncFakeEngine("share-page", stage=extract.SHARE_STAGE, raise_exc=RuntimeError("network reset")),
        _AsyncFakeEngine("yt-dlp", stage=extract.CORE_STAGE, result={"ok": False, "error": "extractor failed"}),
        _AsyncFakeEngine(
            "custom-fallback",
            stage=extract.FALLBACK_STAGE,
            result={"ok": True, "extractor": "custom-fallback", "direct_url": "https://cdn.invalid/ok.mp4"},
        ),
    ]
    trace = _patch_async_orchestration(monkeypatch, engines)

    async def scenario():
        res = await extract.extract_media(NON_CN_URL)
        _assert_no_pending_tasks()
        return res

    result = asyncio.run(scenario())
    assert result["ok"] is True
    assert result["extractor"] == "custom-fallback"
    assert [name for name, _url in trace["started"]] == ["share-page", "yt-dlp", "custom-fallback"]


def test_async_stage_ordering_honors_fallback_stage_metadata(monkeypatch):
    """Contract test: custom stage >= FALLBACK_STAGE never races core on non-CN URLs."""
    # Case 1: core wins -> custom stage-30 and stage-40 fallback engines do not run
    engines = [
        _AsyncFakeEngine("share-page", stage=extract.SHARE_STAGE, result={"ok": False, "error": "no share"}),
        _AsyncFakeEngine("custom-browser", stage=extract.BROWSER_STAGE, result={"ok": False, "error": "no browser"}),
        _AsyncFakeEngine("yt-dlp", stage=extract.CORE_STAGE, result={"ok": True, "extractor": "yt-dlp"}),
        _AsyncFakeEngine("custom-fb-30", stage=extract.FALLBACK_STAGE, result={"ok": True, "extractor": "custom-fb-30"}),
        _AsyncFakeEngine("custom-fb-40", stage=40, result={"ok": True, "extractor": "custom-fb-40"}),
    ]
    trace = _patch_async_orchestration(monkeypatch, engines)

    async def run_once(url: str):
        res = await extract.extract_media(url)
        _assert_no_pending_tasks()
        return res

    res1 = asyncio.run(run_once(NON_CN_URL))
    assert res1["ok"] is True
    assert res1["extractor"] == "yt-dlp"
    assert [name for name, _url in trace["started"]] == ["share-page", "custom-browser", "yt-dlp"]

    # Case 2: core fails -> stage-30 fallback runs after core and wins
    engines[2] = _AsyncFakeEngine("yt-dlp", stage=extract.CORE_STAGE, result={"ok": False, "error": "core failed"})
    trace2 = _patch_async_orchestration(monkeypatch, engines[:4])
    res2 = asyncio.run(run_once(NON_CN_URL))
    assert res2["ok"] is True
    assert res2["extractor"] == "custom-fb-30"
    assert [name for name, _url in trace2["started"]] == [
        "share-page",
        "custom-browser",
        "yt-dlp",
        "custom-fb-30",
    ]


def test_async_cn_stage_ordering_promotes_browser_and_fallback_into_first(monkeypatch):
    engines = [
        _AsyncFakeEngine("share-page", stage=extract.SHARE_STAGE, result={"ok": False, "error": "share fail"}),
        _AsyncFakeEngine("custom-fb-30", stage=extract.FALLBACK_STAGE, result={"ok": True, "extractor": "custom-fb-30"}),
        _AsyncFakeEngine("yt-dlp", stage=extract.CORE_STAGE, result={"ok": True, "extractor": "yt-dlp"}),
    ]
    trace = _patch_async_orchestration(monkeypatch, engines)

    async def scenario():
        res = await extract.extract_media(CN_DETAIL_URL)
        _assert_no_pending_tasks()
        return res

    res = asyncio.run(scenario())
    assert res["ok"] is True
    assert res["extractor"] == "custom-fb-30"
    assert "yt-dlp" not in [name for name, _url in trace["started"]]


def test_async_stage_one_timeout_without_webparser_preserves_core_budget(monkeypatch):
    """Contract test: hanging share-page without webparser is bounded by SHARE_TIMEOUT."""
    monkeypatch.setattr(extract, "SHARE_TIMEOUT", 0.08)
    monkeypatch.setattr(extract, "OVERALL_TIMEOUT", 0.4)
    monkeypatch.setattr(extract, "ENGINE_TIMEOUT", 0.3)

    engines = [
        _AsyncFakeEngine("share-page", stage=extract.SHARE_STAGE, hang=True),
        _AsyncFakeEngine("yt-dlp", stage=extract.CORE_STAGE, result={"ok": True, "extractor": "yt-dlp"}),
    ]
    trace = _patch_async_orchestration(monkeypatch, engines)

    async def scenario():
        res = await extract.extract_media(NON_CN_URL)
        _assert_no_pending_tasks()
        return res

    res = asyncio.run(scenario())
    assert res["ok"] is True
    assert res["extractor"] == "yt-dlp"
    assert trace["timeouts"][0][0] == "share-page"
    assert trace["timeouts"][0][1] == pytest.approx(0.08, abs=0.01)


def test_async_stage_one_timeout_floor_tracks_remaining_engines(monkeypatch):
    """Contract test: stage-one floor applies only when webparser/douyin-browser is remaining."""
    monkeypatch.setattr(extract, "SHARE_TIMEOUT", 4.0)
    monkeypatch.setattr(extract, "WEBPARSER_MIN_S", 15.0)
    monkeypatch.setattr(extract, "BROWSER_MIN_S", 25.0)
    monkeypatch.setattr(extract, "CN_OVERALL_TIMEOUT", 95.0)

    # First pass on CN short URL: only share-page matches -> SHARE_TIMEOUT (4.0)
    # Second pass after share-page resolves to detail URL: webparser matches -> WEBPARSER_MIN_S + 1.0 (16.0)
    engines = [
        _AsyncFakeEngine(
            "share-page",
            stage=extract.SHARE_STAGE,
            matches=lambda u: "douyin.com" in u,
            result={"ok": False, "error": "need detail", "resolved_url": CN_DETAIL_URL},
        ),
        _AsyncFakeEngine(
            "webparser",
            stage=extract.FALLBACK_STAGE,
            matches=lambda u: "/video/" in u,
            result={"ok": True, "extractor": "webparser"},
        ),
    ]
    trace = _patch_async_orchestration(monkeypatch, engines)

    async def scenario():
        res = await extract.extract_media(CN_SHORT_URL)
        _assert_no_pending_tasks()
        return res

    res = asyncio.run(scenario())
    assert res["ok"] is True
    assert res["extractor"] == "webparser"
    assert trace["timeouts"] == [("share-page", 4.0), ("webparser", 16.0)]


def test_async_overall_timeout_exhaustion_cancels_hanging_engines(monkeypatch):
    monkeypatch.setattr(extract, "OVERALL_TIMEOUT", 0.08)
    monkeypatch.setattr(extract, "ENGINE_TIMEOUT", 5.0)

    engines = [
        _AsyncFakeEngine("yt-dlp", stage=extract.CORE_STAGE, hang=True),
        _AsyncFakeEngine("videofetch", stage=extract.CORE_STAGE, hang=True),
    ]
    trace = _patch_async_orchestration(monkeypatch, engines)

    async def scenario():
        res = await extract.extract_media(NON_CN_URL)
        _assert_no_pending_tasks()
        return res

    res = asyncio.run(scenario())
    assert res["ok"] is False
    assert "整体超时" in res["error"]
    assert set(trace["cancelled"]) == {"yt-dlp", "videofetch"}


@pytest.mark.parametrize("bad_result", [None, {}, {"ok": False}, "bad-string", ["unexpected"], 42])
@pytest.mark.usefixtures("mock_public_dns")
def test_async_empty_and_malformed_results_isolate_cleanly(monkeypatch, bad_result):
    """Contract test: non-dict and empty results never crash _race and fall back cleanly."""
    engines = [
        _AsyncFakeEngine("yt-dlp", stage=extract.CORE_STAGE, result=bad_result),
        _AsyncFakeEngine(
            "webparser",
            stage=extract.FALLBACK_STAGE,
            result={"ok": True, "extractor": "webparser", "direct_url": "https://cdn.invalid/ok.mp4"},
        ),
    ]
    _patch_async_orchestration(monkeypatch, engines)

    async def scenario():
        res = await extract.extract_media(NON_CN_URL)
        _assert_no_pending_tasks()
        return res

    res = asyncio.run(scenario())
    assert res["ok"] is True
    assert res["extractor"] == "webparser"


@pytest.mark.usefixtures("mock_public_dns")
def test_async_invalid_media_validation_triggers_failover(monkeypatch):
    """An engine returning ok=True without a direct_url fails validate_result and falls back."""
    engines = [
        _AsyncFakeEngine(
            "yt-dlp",
            stage=extract.CORE_STAGE,
            result={"ok": True, "extractor": "yt-dlp"},  # missing direct_url
            use_worker_validation=True,
        ),
        _AsyncFakeEngine(
            "webparser",
            stage=extract.FALLBACK_STAGE,
            result={
                "ok": True,
                "extractor": "webparser",
                "direct_url": "https://cdn.invalid/ok.mp4",
                "_media_checked": True,
            },
            use_worker_validation=True,
        ),
    ]
    trace = _patch_async_orchestration(monkeypatch, engines)

    async def scenario():
        res = await extract.extract_media(NON_CN_URL)
        _assert_no_pending_tasks()
        return res

    res = asyncio.run(scenario())
    assert res["ok"] is True
    assert res["extractor"] == "webparser"
    assert [name for name, _url in trace["started"]] == ["yt-dlp", "webparser"]


def test_async_concurrent_winners_cancel_loser_with_zero_pending_tasks(monkeypatch):
    async def scenario():
        loser_started = asyncio.Event()
        winner_release = asyncio.Event()
        loser_wait = asyncio.Event()

        engines = [
            _AsyncFakeEngine(
                "fast-core",
                stage=extract.CORE_STAGE,
                wait_event=winner_release,
                result={"ok": True, "extractor": "fast-core"},
            ),
            _AsyncFakeEngine(
                "slow-core",
                stage=extract.CORE_STAGE,
                started_event=loser_started,
                wait_event=loser_wait,
                result={"ok": True, "extractor": "slow-core"},
            ),
        ]
        trace = _patch_async_orchestration(monkeypatch, engines)

        task = asyncio.create_task(extract.extract_media(NON_CN_URL))
        await asyncio.wait_for(loser_started.wait(), timeout=1.0)
        winner_release.set()
        res = await asyncio.wait_for(task, timeout=1.0)
        _assert_no_pending_tasks()
        return res, trace

    res, trace = asyncio.run(scenario())
    assert res["ok"] is True
    assert res["extractor"] == "fast-core"
    assert trace["cancelled"] == ["slow-core"]


def test_async_blocked_result_short_circuits_concurrent_peer(monkeypatch):
    async def scenario():
        peer_started = asyncio.Event()
        blocked_release = asyncio.Event()

        engines = [
            _AsyncFakeEngine(
                "blocked-core",
                stage=extract.CORE_STAGE,
                wait_event=blocked_release,
                result={
                    "ok": True,
                    "extractor": "blocked-core",
                    "direct_url": "https://www.netflix.com/media/video.mp4",
                },
            ),
            _AsyncFakeEngine(
                "peer-core",
                stage=extract.CORE_STAGE,
                started_event=peer_started,
                wait_event=asyncio.Event(),
                result={"ok": True, "extractor": "peer-core"},
            ),
        ]
        trace = _patch_async_orchestration(monkeypatch, engines)

        task = asyncio.create_task(extract.extract_media(NON_CN_URL))
        await asyncio.wait_for(peer_started.wait(), timeout=1.0)
        blocked_release.set()
        res = await asyncio.wait_for(task, timeout=1.0)
        _assert_no_pending_tasks()
        return res, trace

    res, trace = asyncio.run(scenario())
    assert res["ok"] is False
    assert res.get("blocked") is True
    assert "Netflix" in res["error"]
    assert trace["cancelled"] == ["peer-core"]


def test_async_all_engines_fail_aggregates_errors_and_needs_cookie(monkeypatch):
    engines = [
        _AsyncFakeEngine("share-page", stage=extract.SHARE_STAGE, result={"ok": False, "error": "share miss"}),
        _AsyncFakeEngine(
            "yt-dlp",
            stage=extract.CORE_STAGE,
            result={"ok": False, "error": "login required", "needs_cookie": True},
        ),
        _AsyncFakeEngine("lux", stage=extract.FALLBACK_STAGE, result={"ok": False, "error": "lux miss"}),
    ]
    _patch_async_orchestration(monkeypatch, engines)

    async def scenario():
        res = await extract.extract_media(NON_CN_URL)
        _assert_no_pending_tasks()
        return res

    res = asyncio.run(scenario())
    assert res["ok"] is False
    assert res.get("needs_cookie") is True
    assert res.get("hint")
    assert "share-page: share miss" in res["error"]
    assert "yt-dlp: login required" in res["error"]
    assert "lux: lux miss" in res["error"]


def test_async_available_probe_exception_isolation(monkeypatch):
    """Contract test: raising available() is isolated; all-broken returns no-engine error."""
    def boom():
        raise RuntimeError("binary probe crashed")

    # Case 1: one broken probe, one healthy engine
    engines = [
        _AsyncFakeEngine("broken-probe", stage=extract.CORE_STAGE, available=boom),
        _AsyncFakeEngine("yt-dlp", stage=extract.CORE_STAGE, result={"ok": True, "extractor": "yt-dlp"}),
    ]
    _patch_async_orchestration(monkeypatch, engines)
    res = asyncio.run(extract.extract_media(NON_CN_URL))
    assert res["ok"] is True
    assert res["extractor"] == "yt-dlp"

    # Case 2: all probes fail
    _patch_async_orchestration(
        monkeypatch,
        [_AsyncFakeEngine("broken-only", stage=extract.CORE_STAGE, available=boom)],
    )
    res_none = asyncio.run(extract.extract_media(NON_CN_URL))
    assert res_none == {"ok": False, "error": "没有可用的解析引擎"}


def test_async_user_cancellation_cleans_up_all_race_tasks(monkeypatch):
    async def scenario():
        started_a = asyncio.Event()
        started_b = asyncio.Event()
        engines = [
            _AsyncFakeEngine("engine-a", stage=extract.CORE_STAGE, started_event=started_a, wait_event=asyncio.Event()),
            _AsyncFakeEngine("engine-b", stage=extract.CORE_STAGE, started_event=started_b, wait_event=asyncio.Event()),
        ]
        trace = _patch_async_orchestration(monkeypatch, engines)

        task = asyncio.create_task(extract.extract_media(NON_CN_URL))
        await asyncio.wait_for(asyncio.gather(started_a.wait(), started_b.wait()), timeout=1.0)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        _assert_no_pending_tasks()
        return trace

    trace = asyncio.run(scenario())
    assert set(trace["cancelled"]) == {"engine-a", "engine-b"}


# ---------------------------------------------------------------------------
# Layer 2: Real ProcessWork integration tests (picklable top-level engines)
# ---------------------------------------------------------------------------


class _PicklableFastEngine:
    def __init__(self, name: str, stage: int = extract.CORE_STAGE) -> None:
        self.name = name
        self.stage = stage

    def available(self) -> bool:
        return True

    def matches(self, _url: str) -> bool:
        return True

    def extract(self, _url: str) -> dict:
        return {
            "ok": True,
            "extractor": self.name,
            "direct_url": "https://cdn.invalid/video.mp4",
            "_media_checked": True,
            "worker_pid": os.getpid(),
        }


class _PicklableSlowEngine:
    def __init__(self, name: str, stage: int = extract.CORE_STAGE, sleep_s: float = 30.0) -> None:
        self.name = name
        self.stage = stage
        self.sleep_s = sleep_s

    def available(self) -> bool:
        return True

    def matches(self, _url: str) -> bool:
        return True

    def extract(self, _url: str) -> dict:
        time.sleep(self.sleep_s)
        return {
            "ok": True,
            "extractor": self.name,
            "direct_url": "https://cdn.invalid/slow.mp4",
            "_media_checked": True,
        }


class _PicklableSigtermIgnoringEngine:
    def __init__(self, name: str, stage: int = extract.CORE_STAGE, ready_file: str = "") -> None:
        self.name = name
        self.stage = stage
        self.ready_file = ready_file

    def available(self) -> bool:
        return True

    def matches(self, _url: str) -> bool:
        return True

    def extract(self, _url: str) -> dict:
        import signal as _signal
        from pathlib import Path as _Path

        if os.name != "nt":
            _signal.signal(_signal.SIGTERM, _signal.SIG_IGN)
        if self.ready_file:
            _Path(self.ready_file).write_text(str(os.getpid()), encoding="utf-8")
        time.sleep(30.0)
        return {
            "ok": True,
            "extractor": self.name,
            "direct_url": "https://cdn.invalid/sigterm.mp4",
            "_media_checked": True,
        }


class _PicklableDelayedFastEngine:
    def __init__(self, name: str, stage: int = extract.CORE_STAGE, wait_file: str = "") -> None:
        self.name = name
        self.stage = stage
        self.wait_file = wait_file

    def available(self) -> bool:
        return True

    def matches(self, _url: str) -> bool:
        return True

    def extract(self, _url: str) -> dict:
        from pathlib import Path as _Path

        if self.wait_file:
            deadline = time.monotonic() + 5.0
            while not _Path(self.wait_file).exists() and time.monotonic() < deadline:
                time.sleep(0.01)
        return {
            "ok": True,
            "extractor": self.name,
            "direct_url": "https://cdn.invalid/fast-win.mp4",
            "_media_checked": True,
            "worker_pid": os.getpid(),
            "finished_at": time.monotonic(),
        }


@pytest.mark.usefixtures("mock_public_dns")
def test_process_work_concurrent_win_terminates_loser_and_releases_slots(monkeypatch):
    baseline = {c.pid for c in multiprocessing.active_children()}
    worker = ProcessWork(2)
    browser_admission = CapacityLimiter(1)

    async def fake_expand(url: str) -> str:
        return url

    monkeypatch.setattr(extract, "EXTRACT_PROCESS_WORK", worker)
    monkeypatch.setattr(extract, "BROWSER_ADMISSION", browser_admission)
    monkeypatch.setattr(extract, "_expand_share", fake_expand)
    monkeypatch.setattr(
        extract,
        "get_engines",
        lambda: [
            _PicklableFastEngine("fast-worker", stage=extract.CORE_STAGE),
            _PicklableSlowEngine("slow-worker", stage=extract.CORE_STAGE, sleep_s=30.0),
        ],
    )

    async def scenario():
        try:
            result = await extract.extract_media(NON_CN_URL)
            _assert_no_pending_tasks()
            await worker.wait_reaped()
            idle_pids = {w.process.pid for w in worker._idle}
            assert idle_pids == {result["worker_pid"]}
            active_pids = {child.pid for child in multiprocessing.active_children()}
            assert active_pids - baseline == idle_pids
            assert worker._limiter.active == 0
            assert browser_admission.active == 0
            return result
        finally:
            await worker.close()
            assert not worker._reap_futures

    result = asyncio.run(scenario())
    assert result["ok"] is True
    assert result["extractor"] == "fast-worker"
    assert worker._limiter.active == 0
    assert browser_admission.active == 0
    _assert_no_leaked_children(baseline)


@pytest.mark.usefixtures("mock_public_dns")
def test_process_work_timeout_failover_to_healthy_engine(monkeypatch):
    baseline = {c.pid for c in multiprocessing.active_children()}
    worker = ProcessWork(2)
    browser_admission = CapacityLimiter(1)

    async def fake_expand(url: str) -> str:
        return url

    monkeypatch.setattr(extract, "EXTRACT_PROCESS_WORK", worker)
    monkeypatch.setattr(extract, "BROWSER_ADMISSION", browser_admission)
    monkeypatch.setattr(extract, "_expand_share", fake_expand)
    monkeypatch.setattr(extract, "SHARE_TIMEOUT", 0.2)
    monkeypatch.setattr(extract, "OVERALL_TIMEOUT", 8.0)
    monkeypatch.setattr(extract, "ENGINE_TIMEOUT", 5.0)
    monkeypatch.setattr(
        extract,
        "get_engines",
        lambda: [
            _PicklableSlowEngine("share-page", stage=extract.SHARE_STAGE, sleep_s=30.0),
            _PicklableFastEngine("yt-dlp", stage=extract.CORE_STAGE),
        ],
    )

    async def scenario():
        try:
            result = await extract.extract_media(NON_CN_URL)
            _assert_no_pending_tasks()
            await worker.wait_reaped()
            idle_pids = {w.process.pid for w in worker._idle}
            assert idle_pids == {result["worker_pid"]}
            active_pids = {child.pid for child in multiprocessing.active_children()}
            assert active_pids - baseline == idle_pids
            assert worker._limiter.active == 0
            assert browser_admission.active == 0
            return result
        finally:
            await worker.close()
            assert not worker._reap_futures

    result = asyncio.run(scenario())
    assert result["ok"] is True
    assert result["extractor"] == "yt-dlp"
    assert worker._limiter.active == 0
    assert browser_admission.active == 0
    _assert_no_leaked_children(baseline)


def test_process_work_user_cancellation_releases_browser_and_worker_leases(monkeypatch):
    baseline = {c.pid for c in multiprocessing.active_children()}
    worker = ProcessWork(2)
    browser_admission = CapacityLimiter(1)

    async def fake_expand(url: str) -> str:
        return url

    monkeypatch.setattr(extract, "EXTRACT_PROCESS_WORK", worker)
    monkeypatch.setattr(extract, "BROWSER_ADMISSION", browser_admission)
    monkeypatch.setattr(extract, "_expand_share", fake_expand)
    monkeypatch.setattr(
        extract,
        "get_engines",
        lambda: [_PicklableSlowEngine("douyin-browser", stage=extract.BROWSER_STAGE, sleep_s=30.0)],
    )

    async def scenario():
        try:
            task = asyncio.create_task(extract.extract_media(CN_DETAIL_URL))
            deadline = time.monotonic() + 3.0
            while browser_admission.active == 0 or worker._limiter.active == 0:
                assert time.monotonic() < deadline, "Browser worker did not acquire leases in time"
                await asyncio.sleep(0.02)
            task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await task
            _assert_no_pending_tasks()
            await worker.wait_reaped()
        finally:
            await worker.close()
            assert not worker._reap_futures

    asyncio.run(scenario())
    assert browser_admission.active == 0
    assert worker._limiter.active == 0
    _assert_no_leaked_children(baseline)


def test_process_work_resource_busy_exhaustion_releases_all_leases(monkeypatch):
    baseline = {c.pid for c in multiprocessing.active_children()}
    worker = ProcessWork(1)
    browser_admission = CapacityLimiter(1)

    async def fake_expand(url: str) -> str:
        return url

    monkeypatch.setattr(extract, "EXTRACT_PROCESS_WORK", worker)
    monkeypatch.setattr(extract, "BROWSER_ADMISSION", browser_admission)
    monkeypatch.setattr(extract, "_expand_share", fake_expand)

    # Case 1: EXTRACT_PROCESS_WORK slot exhausted
    monkeypatch.setattr(
        extract,
        "get_engines",
        lambda: [_PicklableFastEngine("yt-dlp", stage=extract.CORE_STAGE)],
    )
    held_worker = worker._limiter.try_acquire()
    assert held_worker is not None
    try:
        res_worker_busy = asyncio.run(extract.extract_media(NON_CN_URL))
    finally:
        held_worker.release()
    assert res_worker_busy["ok"] is False
    assert res_worker_busy.get("busy") is True
    assert worker._limiter.active == 0

    # Case 2: BROWSER_ADMISSION slot exhausted
    monkeypatch.setattr(
        extract,
        "get_engines",
        lambda: [_PicklableFastEngine("douyin-browser", stage=extract.BROWSER_STAGE)],
    )
    held_browser = browser_admission.try_acquire()
    assert held_browser is not None
    try:
        res_browser_busy = asyncio.run(extract.extract_media(CN_DETAIL_URL))
    finally:
        held_browser.release()
    assert res_browser_busy["ok"] is False
    assert res_browser_busy.get("busy") is True
    assert browser_admission.active == 0
    assert worker._limiter.active == 0
    _assert_no_leaked_children(baseline)


@pytest.mark.skipif(os.name == "nt", reason="POSIX SIGTERM-ignoring process-group reaping")
@pytest.mark.usefixtures("mock_public_dns")
def test_race_returns_immediately_with_sigterm_ignoring_loser(monkeypatch, tmp_path):
    baseline = {c.pid for c in multiprocessing.active_children()}
    worker = ProcessWork(2)
    browser_admission = CapacityLimiter(1)
    ready_file = tmp_path / "sigterm_ready.pid"

    monkeypatch.setattr(extract, "EXTRACT_PROCESS_WORK", worker)
    monkeypatch.setattr(extract, "BROWSER_ADMISSION", browser_admission)

    async def scenario():
        try:
            # Warm two workers so spawn time is excluded from race return latency.
            await asyncio.gather(
                worker.run(os.getpid, timeout=10.0),
                worker.run(os.getpid, timeout=10.0),
            )
            engines = [
                _PicklableSigtermIgnoringEngine("stubborn-loser", ready_file=str(ready_file)),
                _PicklableDelayedFastEngine("fast-winner", wait_file=str(ready_file)),
            ]
            winner, errors, _needs_cookie = await extract._race(
                engines,
                NON_CN_URL,
                deadline=time.monotonic() + 10.0,
                per_timeout=10.0,
            )
            returned_at = time.monotonic()
            _assert_no_pending_tasks()
            assert winner is not None and winner["ok"] is True
            assert winner["extractor"] == "fast-winner"
            stall_ms = (returned_at - winner["finished_at"]) * 1000.0
            assert stall_ms < 50.0, f"_race stalled {stall_ms:.1f}ms waiting for SIGTERM-ignoring loser"
            await worker.wait_reaped()
            assert worker._limiter.active == 0
            assert not worker._reap_futures
            idle_pids = {w.process.pid for w in worker._idle}
            assert idle_pids == {winner["worker_pid"]}
            active_pids = {child.pid for child in multiprocessing.active_children()}
            assert active_pids - baseline == idle_pids
        finally:
            await worker.close()
            assert not worker._reap_futures

    asyncio.run(scenario())
    _assert_no_leaked_children(baseline)


@pytest.mark.usefixtures("mock_public_dns")
def test_webparser_async_cancels_losers_without_process_work_churn(monkeypatch):
    import httpx
    from app import media_validation
    from app.engines import webparser

    baseline = {c.pid for c in multiprocessing.active_children()}
    worker = ProcessWork(2)
    browser_admission = CapacityLimiter(1)
    cancelled_backends: list[str] = []
    created_clients: list[httpx.AsyncClient] = []

    mp4_header = b"\x00\x00\x00\x18ftypisom\x00\x00\x02\x00isomiso2"

    def fake_policy_async_client(**kwargs):
        async def handler(request: httpx.Request) -> httpx.Response:
            if request.url.host == "media.test":
                return httpx.Response(200, content=mp4_header, headers={"Content-Type": "video/mp4"})
            return httpx.Response(404)

        kwargs["transport"] = httpx.MockTransport(handler)
        client = httpx.AsyncClient(**kwargs)
        created_clients.append(client)
        return client

    async def fast_17change(_client, url: str) -> dict:
        await asyncio.sleep(0.01)
        return {
            "ok": True,
            "title": "async-win",
            "ext": "mp4",
            "filesize": None,
            "thumbnail": None,
            "extractor": "webparser",
            "extractor_key": "17change",
            "platform": "douyin",
            "direct_url": "https://media.test/win.mp4",
            "needs_merge": False,
            "page_url": url,
        }

    def make_slow_backend(name: str):
        async def _slow(_client, _url: str) -> dict:
            try:
                await asyncio.sleep(30.0)
                return {"ok": False, "error": f"{name}: unexpected"}
            except asyncio.CancelledError:
                cancelled_backends.append(name)
                raise

        return _slow

    async def fake_expand(url: str) -> str:
        return url

    monkeypatch.setattr(extract, "EXTRACT_PROCESS_WORK", worker)
    monkeypatch.setattr(extract, "BROWSER_ADMISSION", browser_admission)
    monkeypatch.setattr(extract, "_expand_share", fake_expand)
    monkeypatch.setattr(webparser, "policy_async_client", fake_policy_async_client)
    monkeypatch.setattr(media_validation, "policy_async_client", fake_policy_async_client)
    monkeypatch.setattr(webparser, "_try_17change_async", fast_17change)
    monkeypatch.setattr(webparser, "_try_evil0ctal_async", make_slow_backend("douyin.wtf"))
    monkeypatch.setattr(webparser, "_try_yujn_async", make_slow_backend("yujn"))
    monkeypatch.setattr(webparser, "_try_tenapi_async", make_slow_backend("tenapi"))
    monkeypatch.setattr(extract, "get_engines", lambda: [webparser.WebParserEngine()])

    async def scenario():
        try:
            # Pre-warm two workers and ensure webparser does not touch or churn them.
            warm_pids = set(
                await asyncio.gather(
                    worker.run(os.getpid, timeout=10.0),
                    worker.run(os.getpid, timeout=10.0),
                )
            )
            assert len(worker._idle) == 2

            result = await extract.extract_media(CN_DETAIL_URL)
            _assert_no_pending_tasks()
            assert result["ok"] is True
            assert result["extractor"] == "webparser"
            assert result["extractor_key"] == "17change"
            assert result["media_verification"] == "header"
            assert set(cancelled_backends) == {"douyin.wtf", "yujn", "tenapi"}
            # Both webparser and media_validation keep pooled clients open until shutdown.
            pooled_validation = media_validation._CLIENT
            pooled_webparser = webparser._CLIENT
            assert pooled_validation is not None and not pooled_validation.is_closed
            assert pooled_webparser is not None and not pooled_webparser.is_closed
            assert set(created_clients) == {pooled_validation, pooled_webparser}
            await media_validation.close_client()
            await webparser.close_client()
            assert all(c.is_closed for c in created_clients)
            assert len(worker._idle) == 2
            assert {w.process.pid for w in worker._idle} == warm_pids
            assert worker._limiter.active == 0
        finally:
            await media_validation.close_client()
            await webparser.close_client()
            await worker.close()
            assert not worker._reap_futures

    asyncio.run(scenario())
    _assert_no_leaked_children(baseline)


@pytest.mark.skipif(os.name == "nt", reason="POSIX SIGTERM-ignoring lease handoff verification")
@pytest.mark.usefixtures("mock_public_dns")
def test_leases_stay_held_while_reaping_in_background_and_admit_after_reap(monkeypatch, tmp_path):
    baseline = {c.pid for c in multiprocessing.active_children()}
    worker = ProcessWork(1)
    browser_admission = CapacityLimiter(1)
    ready_file = tmp_path / "browser_ready.pid"

    async def fake_expand(url: str) -> str:
        return url

    monkeypatch.setattr(extract, "EXTRACT_PROCESS_WORK", worker)
    monkeypatch.setattr(extract, "BROWSER_ADMISSION", browser_admission)
    monkeypatch.setattr(extract, "_expand_share", fake_expand)

    async def scenario():
        try:
            # Warm the single worker so SIGTERM handler installs immediately.
            await worker.run(os.getpid, timeout=10.0)
            monkeypatch.setattr(
                extract,
                "get_engines",
                lambda: [
                    _PicklableSigtermIgnoringEngine(
                        "douyin-browser",
                        stage=extract.BROWSER_STAGE,
                        ready_file=str(ready_file),
                    )
                ],
            )
            task = asyncio.create_task(extract.extract_media(CN_DETAIL_URL))
            deadline = time.monotonic() + 5.0
            while not ready_file.exists():
                assert time.monotonic() < deadline, "SIGTERM-ignoring browser worker did not start"
                await asyncio.sleep(0.01)

            task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await task
            _assert_no_pending_tasks()

            # While background reaping waits out the 250ms SIGTERM grace period, both leases stay held.
            assert worker._limiter.active == 1
            assert browser_admission.active == 1

            # Both ProcessWork and BROWSER_ADMISSION must reject new work with ResourceBusy.
            monkeypatch.setattr(
                extract,
                "get_engines",
                lambda: [_PicklableFastEngine("yt-dlp", stage=extract.CORE_STAGE)],
            )
            busy_worker = await extract.extract_media(NON_CN_URL)
            assert busy_worker["ok"] is False and busy_worker.get("busy") is True

            monkeypatch.setattr(
                extract,
                "get_engines",
                lambda: [_PicklableFastEngine("douyin-browser", stage=extract.BROWSER_STAGE)],
            )
            busy_browser = await extract.extract_media(CN_DETAIL_URL)
            assert busy_browser["ok"] is False and busy_browser.get("busy") is True

            # Once reaping finishes, both leases are released and new work is admitted.
            await worker.wait_reaped()
            assert worker._limiter.active == 0
            assert browser_admission.active == 0

            admitted = await extract.extract_media(CN_DETAIL_URL)
            assert admitted["ok"] is True
            assert admitted["extractor"] == "douyin-browser"
        finally:
            await worker.close()
            assert not worker._reap_futures

    asyncio.run(scenario())
    assert worker._limiter.active == 0
    assert browser_admission.active == 0
    _assert_no_leaked_children(baseline)
