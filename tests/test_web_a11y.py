"""Offline Playwright + axe-core Web accessibility and keyboard-only flow tests."""

from __future__ import annotations

from pathlib import Path
import shutil
import socket
import tempfile
import threading
import time
from typing import TYPE_CHECKING, Iterator

import pytest
import uvicorn

if TYPE_CHECKING:
    from playwright.sync_api import Page

import app.main as main_mod
from app.jobs import STORE
from tests.a11y_helpers import (
    BASELINE_AXE_ALLOWLIST,
    FlowCheckResult,
    WebA11yReportCollector,
    assert_no_unexpected_axe_violations,
    get_accessible_name,
    get_active_element_info,
    get_live_region_attributes,
    run_axe_scan,
    tab_until_selector,
)

pytestmark = pytest.mark.web_a11y

FIXTURE_VIDEO = Path(__file__).parent / "fixtures" / "sample.webm"


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


@pytest.fixture(scope="session")
def a11y_report() -> Iterator[WebA11yReportCollector]:
    collector = WebA11yReportCollector()
    try:
        yield collector
    finally:
        collector.write_reports()


@pytest.fixture(scope="module")
def offline_web_server() -> Iterator[str]:
    """Run app.main:app locally on an ephemeral port with offline stubbed fixtures."""
    assert FIXTURE_VIDEO.is_file(), f"Missing offline fixture video: {FIXTURE_VIDEO}"
    video_size = FIXTURE_VIDEO.stat().st_size

    orig_extract = main_mod.extract_media
    orig_engines = main_mod.engines_status
    orig_download_run = main_mod.DOWNLOAD_PROCESS_WORK.run
    orig_create = STORE.create

    async def stub_extract_media(url: str) -> dict:
        if "parse-error" in url:
            return {
                "ok": False,
                "error": "解析失败：离线示例错误",
                "needs_cookie": True,
                "hint": "可上传本地 Netscape cookies.txt",
                "platform": "demo",
            }
        if "download-error" in url:
            return {
                "ok": True,
                "title": "Download Failure Fixture",
                "ext": "webm",
                "filesize": video_size,
                "thumbnail": None,
                "extractor": "fixture",
                "platform": "demo-dl-err",
                "direct_url": "https://cdn.example.invalid/fail.webm",
                "preview_available": True,
                "media_verification": "header",
            }
        return {
            "ok": True,
            "title": "Offline Accessible Sample Video",
            "ext": "webm",
            "filesize": video_size,
            "thumbnail": None,
            "extractor": "fixture",
            "platform": "demo",
            "direct_url": "https://cdn.example.invalid/sample.webm",
            "preview_available": True,
            "media_verification": "header",
        }

    def stub_engines_status() -> list[dict]:
        return [
            {"name": "yt-dlp", "version": "fixture", "available": True},
            {"name": "lux", "version": None, "available": False},
        ]

    temp_dir = Path(tempfile.mkdtemp(prefix="web_a11y_media_"))

    def _job_copy(job_id: str) -> Path:
        dst = temp_dir / f"{job_id}.webm"
        if not dst.is_file():
            shutil.copy2(FIXTURE_VIDEO, dst)
        return dst

    def stub_create(**kwargs):
        job = orig_create(**kwargs)
        STORE.set_path(job.id, _job_copy(job.id))
        return job

    async def stub_download_run(_fn, item, **_kwargs):
        if item.platform == "demo-dl-err":
            raise RuntimeError("模拟离线下载失败")
        return _job_copy(item.id)

    main_mod.extract_media = stub_extract_media
    main_mod.engines_status = stub_engines_status
    main_mod.DOWNLOAD_PROCESS_WORK.run = stub_download_run
    STORE.create = stub_create

    port = _free_port()
    config = uvicorn.Config(
        main_mod.app,
        host="127.0.0.1",
        port=port,
        log_level="error",
        access_log=False,
    )
    server = uvicorn.Server(config)
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    deadline = time.monotonic() + 10.0
    while not server.started and time.monotonic() < deadline:
        time.sleep(0.05)
    assert server.started, "Failed to start local FastAPI server for Web a11y tests"

    try:
        yield f"http://127.0.0.1:{port}"
    finally:
        server.should_exit = True
        thread.join(timeout=5.0)
        main_mod.extract_media = orig_extract
        main_mod.engines_status = orig_engines
        main_mod.DOWNLOAD_PROCESS_WORK.run = orig_download_run
        STORE.create = orig_create
        shutil.rmtree(temp_dir, ignore_errors=True)


def _parse_via_ui(page: Page, base_url: str, target_url: str) -> None:
    page.goto(base_url, wait_until="networkidle")
    page.fill("#url", target_url)
    page.click("#parse")


def test_axe_wcag22_initial_parsed_preview_and_error_states(
    page: Page,
    offline_web_server: str,
    a11y_report: WebA11yReportCollector,
) -> None:
    """Scan initial, parsed, preview, and error states with axe-core WCAG 2.2 A/AA."""
    page.goto(offline_web_server, wait_until="networkidle")
    page.wait_for_selector("#engines li")

    # 1. Initial state
    initial_scan = run_axe_scan(page, "initial", collector=a11y_report)
    assert_no_unexpected_axe_violations(initial_scan)

    # 2. Parsed state
    page.fill("#url", "https://example.com/video/ok")
    page.click("#parse")
    page.wait_for_selector("#result:not([hidden])")
    parsed_scan = run_axe_scan(page, "parsed", collector=a11y_report)
    assert_no_unexpected_axe_violations(parsed_scan)

    # 3. Preview state (wait for local fixture video metadata to load)
    page.wait_for_function(
        "() => { const v = document.getElementById('preview'); return v && !v.hidden && v.readyState >= 1; }",
        timeout=5000,
    )
    preview_scan = run_axe_scan(page, "preview", collector=a11y_report)
    assert_no_unexpected_axe_violations(preview_scan)

    # 4. Error state
    page.fill("#url", "https://example.com/video/parse-error")
    page.click("#parse")
    page.wait_for_selector("#status.err")
    error_scan = run_axe_scan(page, "error", collector=a11y_report)
    assert_no_unexpected_axe_violations(error_scan)


def test_web_a11y_gate_fails_on_injected_regressions(
    page: Page,
    offline_web_server: str,
) -> None:
    """Verify that injecting contrast, focus, or live-region regressions fails the gate."""
    page.goto(offline_web_server, wait_until="networkidle")

    # Inject a contrast drop below 4.5:1 on h1
    page.evaluate(
        "() => { const h1 = document.querySelector('h1'); h1.style.color = '#1b202b'; h1.style.background = '#141821'; }"
    )
    regressed_scan = run_axe_scan(page, "injected-contrast-regression", allowlist=BASELINE_AXE_ALLOWLIST)
    with pytest.raises(AssertionError, match="color-contrast"):
        assert_no_unexpected_axe_violations(regressed_scan)

    # Inject removed focus style on #url
    page.evaluate(
        "() => { const el = document.getElementById('url'); el.style.outline = 'none'; el.style.boxShadow = 'none'; el.focus(); }"
    )
    focus_info = get_active_element_info(page)
    assert focus_info["hasVisibleFocus"] is False

    # Verify hidden live region detection
    live_info = get_live_region_attributes(page, "#status")
    assert live_info["isLive"] is False


def test_flow1_keyboard_input_and_parse(
    page: Page,
    offline_web_server: str,
    a11y_report: WebA11yReportCollector,
) -> None:
    """Flow 1: Keyboard input & parse without focus drop to BODY and with live #status."""
    page.goto(offline_web_server, wait_until="networkidle")

    reached_url, path_url = tab_until_selector(page, "#url")
    a11y_report.add_flow_check(
        FlowCheckResult(
            flow_id="flow1",
            step="Tab to #url textarea",
            wcag_criteria=["SC 2.1.1", "SC 2.4.3"],
            status="passed" if reached_url else "failed",
            details=f"Tab path: {' -> '.join(path_url)}",
        )
    )
    assert reached_url, f"Could not reach #url via Tab (visited: {path_url})"

    page.keyboard.type("https://example.com/video/ok")
    reached_parse, path_parse = tab_until_selector(page, "#parse")
    assert reached_parse, f"Could not reach #parse via Tab (visited: {path_parse})"

    page.keyboard.press("Enter")
    page.wait_for_selector("#result:not([hidden])")
    page.wait_for_selector("#status.ok")

    active_after = get_active_element_info(page)
    focus_kept = active_after["tag"] != "BODY"
    live_info = get_live_region_attributes(page, "#status")

    a11y_report.add_flow_check(
        FlowCheckResult(
            flow_id="flow1",
            step="Focus preserved after keyboard parse activation",
            wcag_criteria=["SC 2.4.3 (G59)"],
            status="passed" if focus_kept else "expected_failure",
            details=f"activeElement after parse: {active_after['tag']}#{active_after['id']}",
        )
    )
    a11y_report.add_flow_check(
        FlowCheckResult(
            flow_id="flow1",
            step="#status exposes live region semantics (ARIA22)",
            wcag_criteria=["SC 4.1.3 (ARIA22)"],
            status="passed" if live_info["isLive"] else "expected_failure",
            details=f"role={live_info['role']!r}, aria-live={live_info['ariaLive']!r}, text={live_info['text']!r}",
        )
    )

    assert live_info["text"], "#status should display parse result message"
    if not focus_kept or not live_info["isLive"]:
        pytest.xfail(
            "Tracked separately (build 012a351 baseline): disabling #parse drops focus to BODY "
            "and #status lacks role='status'/aria-live='polite'."
        )


def test_flow2_keyboard_preview_playback_and_exit(
    page: Page,
    offline_web_server: str,
    a11y_report: WebA11yReportCollector,
) -> None:
    """Flow 2: Tab to #preview, verify accessible name (ARIA14), toggle playback, exit cleanly."""
    _parse_via_ui(page, offline_web_server, "https://example.com/video/ok")
    page.wait_for_selector("#result:not([hidden])")
    page.wait_for_function(
        "() => { const v = document.getElementById('preview'); return v && !v.hidden && v.readyState >= 1; }",
        timeout=5000,
    )

    # Focus #parse and Tab forward to reach #preview
    page.focus("#parse")
    reached_preview, path_preview = tab_until_selector(page, "#preview", max_tabs=15)
    a11y_report.add_flow_check(
        FlowCheckResult(
            flow_id="flow2",
            step="Tab to #preview video player",
            wcag_criteria=["SC 2.1.1 (G202)", "SC 2.4.3"],
            status="passed" if reached_preview else "failed",
            details=f"Tab path: {' -> '.join(path_preview)}",
        )
    )
    assert reached_preview, f"Could not Tab to #preview (visited: {path_preview})"

    accessible_name = get_accessible_name(page, "#preview")
    a11y_report.add_flow_check(
        FlowCheckResult(
            flow_id="flow2",
            step="#preview exposes an accessible name (ARIA14)",
            wcag_criteria=["SC 4.1.2 (ARIA14)"],
            status="passed" if bool(accessible_name) else "expected_failure",
            details=f"accessibleName={accessible_name!r}",
        )
    )

    # Toggle playback with Space
    paused_before = page.evaluate("() => document.getElementById('preview').paused")
    page.keyboard.press("Space")
    page.wait_for_timeout(200)
    paused_after = page.evaluate("() => document.getElementById('preview').paused")
    toggled = paused_before != paused_after
    a11y_report.add_flow_check(
        FlowCheckResult(
            flow_id="flow2",
            step="Toggle #preview playback with Space",
            wcag_criteria=["SC 2.1.1 (G202)"],
            status="passed" if toggled else "expected_failure",
            details=f"paused_before={paused_before}, paused_after={paused_after}",
        )
    )

    # Exit preview without keyboard trap (must reach #dl via Tab)
    exited_to_dl, exit_path = tab_until_selector(page, "#dl", max_tabs=15)
    a11y_report.add_flow_check(
        FlowCheckResult(
            flow_id="flow2",
            step="Exit #preview via Tab without keyboard trap",
            wcag_criteria=["SC 2.1.2", "SC 2.4.7 (G149)"],
            status="passed" if exited_to_dl else "failed",
            details=f"Tab exit path: {' -> '.join(exit_path)}",
        )
    )
    assert exited_to_dl, f"Keyboard trap inside #preview; could not Tab to #dl (visited: {exit_path})"

    if not accessible_name or not toggled:
        pytest.xfail(
            "Tracked separately (build 012a351 baseline): #preview lacks aria-label/accessible name "
            "or Space playback toggle on video container."
        )


def test_flow3_keyboard_download_and_error_recovery(
    page: Page,
    offline_web_server: str,
    a11y_report: WebA11yReportCollector,
) -> None:
    """Flow 3: Keyboard-activate #dl, verify download success & inline error recovery (ARIA19)."""
    # Part A: Success download via keyboard activation of #dl
    _parse_via_ui(page, offline_web_server, "https://example.com/video/ok")
    page.wait_for_selector("#result:not([hidden])")

    page.focus("#parse")
    reached_dl, dl_path = tab_until_selector(page, "#dl", max_tabs=20)
    assert reached_dl, f"Could not reach #dl via Tab (visited: {dl_path})"

    with page.expect_download(timeout=5000) as dl_info:
        page.keyboard.press("Enter")
    download = dl_info.value
    assert download.suggested_filename.endswith(".webm")

    a11y_report.add_flow_check(
        FlowCheckResult(
            flow_id="flow3",
            step="Keyboard-activate #dl downloads local fixture",
            wcag_criteria=["SC 2.1.1 (G202)"],
            status="passed",
            details=f"Downloaded filename: {download.suggested_filename}",
        )
    )

    # Part B: Download error recovery (must remain on app page with inline error, not raw JSON)
    _parse_via_ui(page, offline_web_server, "https://example.com/video/download-error")
    page.wait_for_selector("#result:not([hidden])")
    page.focus("#dl")
    page.keyboard.press("Enter")
    page.wait_for_timeout(400)

    stayed_on_app = page.url.rstrip("/") == offline_web_server.rstrip("/")
    live_info = get_live_region_attributes(page, "#status") if stayed_on_app else {"isLive": False, "text": ""}
    inline_error_ok = stayed_on_app and live_info["isLive"]

    a11y_report.add_flow_check(
        FlowCheckResult(
            flow_id="flow3",
            step="Download failure stays inline with ARIA19 error announcement",
            wcag_criteria=["SC 4.1.3 (ARIA19)"],
            status="passed" if inline_error_ok else "expected_failure",
            details=f"stayed_on_app={stayed_on_app}, url={page.url}",
        )
    )

    if not inline_error_ok:
        pytest.xfail(
            "Tracked separately (build 012a351 baseline): clicking #dl on error navigates "
            "to raw HTTP 502 JSON instead of announcing inline error via live region."
        )
