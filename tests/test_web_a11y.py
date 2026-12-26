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
    assert_control_border_contrast,
    assert_no_horizontal_overflow,
    assert_no_unexpected_axe_violations,
    get_accessible_name,
    get_active_element_info,
    get_live_region_attributes,
    measure_control_border_contrast,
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
        if "long-parse-error" in url:
            return {
                "ok": False,
                "error": (
                    "解析失败：https://cdn-edge-node-01.example.invalid/v2/streams/"
                    "very_long_unspaced_upstream_error_token_0123456789abcdef0123456789abcdef/manifest.m3u8"
                ),
                "needs_cookie": True,
                "hint": "可上传本地Netscape_cookies_file_without_spaces_0123456789abcdef.txt",
                "platform": "demo",
            }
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
        if "long-title" in url:
            return {
                "ok": True,
                "title": (
                    "SuperLongUnspacedVideoTitleAndFilename_0123456789abcdefghijklmnopqrstuvwxyz"
                    "_ABCDEFGHIJKLMNOPQRSTUVWXYZ_9876543210_final_export_v2"
                ),
                "ext": "webm",
                "filesize": video_size,
                "thumbnail": None,
                "extractor": "fixture",
                "platform": "demo-long-platform-name-for-wrapping",
                "direct_url": "https://cdn.example.invalid/long-sample.webm",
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
        if job.platform != "demo-dl-err":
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


@pytest.fixture(autouse=True)
def restrict_browser_to_local_fixtures(page: Page, offline_web_server: str):
    def handle(route):
        url = route.request.url
        if not url.startswith(offline_web_server + "/"):
            route.abort()
        elif url.startswith(offline_web_server + "/api/preview?"):
            route.fulfill(path=FIXTURE_VIDEO, content_type="video/webm")
        else:
            route.continue_()

    page.route("**/*", handle)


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
    page.wait_for_function("() => document.querySelector('#statusError').textContent.trim().length > 0")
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

    # Verify hidden live region detection after an injected regression.
    page.evaluate("document.querySelector('#status').hidden = true")
    live_info = get_live_region_attributes(page, "#status")
    assert live_info["isLive"] is False

    # Inject a low-contrast border below 3.0:1 on #url and verify the gate fails.
    page.evaluate("() => { document.getElementById('url').style.borderColor = '#2a3140'; }")
    with pytest.raises(AssertionError, match="Control border contrast below WCAG 1.4.11"):
        assert_control_border_contrast(page, ["#url"])


def test_control_border_contrast_meets_wcag_1_4_11(
    page: Page,
    offline_web_server: str,
    a11y_report: WebA11yReportCollector,
) -> None:
    """Verify >= 3.0:1 computed border contrast across all interactive form and ghost controls."""
    all_controls = [
        "#url",
        "#cookiesFile",
        "#cookiesBrowser",
        "#clear",
        "#paste",
        "#togglePreview",
        "#copyDirect",
        "#dlRetry",
    ]
    checked: dict[str, dict] = {}

    # 1. Initial state: #url, #clear, #paste are visible; hidden controls are skipped
    page.goto(offline_web_server, wait_until="networkidle")
    initial_results = assert_control_border_contrast(page, all_controls)
    by_sel = {r["selector"]: r for r in initial_results}
    for sel in ("#url", "#clear", "#paste"):
        assert not by_sel[sel]["skipped"], f"Expected {sel} to be visible and checked"
        checked[sel] = by_sel[sel]
    for sel in ("#cookiesFile", "#cookiesBrowser", "#togglePreview", "#copyDirect", "#dlRetry"):
        assert by_sel[sel]["skipped"] and by_sel[sel]["reason"] == "hidden"

    # Disabled controls are exempt under WCAG 1.4.11 and must be skipped
    page.evaluate("() => { document.getElementById('clear').setAttribute('aria-disabled', 'true'); }")
    disabled_check = measure_control_border_contrast(page, ["#clear"])[0]
    assert disabled_check["skipped"] and disabled_check["reason"] == "disabled"
    page.evaluate("() => { document.getElementById('clear').removeAttribute('aria-disabled'); }")

    # 2. Expanded cookie options: #cookiesFile and #cookiesBrowser become visible
    page.click(".cookie-opt summary")
    cookie_results = assert_control_border_contrast(page, ["#cookiesFile", "#cookiesBrowser"])
    for r in cookie_results:
        assert not r["skipped"], f"Expected {r['selector']} to be visible after expanding details"
        checked[r["selector"]] = r

    # 3. Parsed + preview state: #togglePreview and #copyDirect become visible
    page.fill("#url", "https://example.com/video/ok")
    page.click("#parse")
    page.wait_for_selector("#result:not([hidden])")
    page.wait_for_selector("#togglePreview:not([hidden])")
    page.wait_for_selector("#copyDirect:not([hidden])")
    parsed_results = assert_control_border_contrast(page, ["#togglePreview", "#copyDirect"])
    for r in parsed_results:
        assert not r["skipped"], f"Expected {r['selector']} to be visible in parsed state"
        checked[r["selector"]] = r

    # 4. Download error state: #dlRetry becomes visible
    _parse_via_ui(page, offline_web_server, "https://example.com/video/download-error")
    page.wait_for_selector("#result:not([hidden])")
    page.click("#dl")
    page.wait_for_selector("#dlErrorActions:not([hidden])")
    retry_results = assert_control_border_contrast(page, ["#dlRetry"])
    assert not retry_results[0]["skipped"], "Expected #dlRetry to be visible in download error state"
    checked["#dlRetry"] = retry_results[0]

    assert set(checked.keys()) == set(all_controls)
    min_measured = min(r["contrast_ratio"] for r in checked.values())
    a11y_report.add_flow_check(
        FlowCheckResult(
            flow_id="contrast-1.4.11",
            step="Interactive form and ghost button borders meet >= 3.0:1 contrast",
            wcag_criteria=["SC 1.4.11 (G209)"],
            status="passed",
            details=f"Checked {len(checked)} controls; minimum contrast={min_measured:.2f}:1",
        )
    )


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
    focus_kept = active_after["id"] == "title"
    live_info = get_live_region_attributes(page, "#status")

    a11y_report.add_flow_check(
        FlowCheckResult(
            flow_id="flow1",
            step="Focus preserved after keyboard parse activation",
            wcag_criteria=["SC 2.4.3 (G59)"],
            status="passed" if focus_kept else "failed",
            details=f"activeElement after parse: {active_after['tag']}#{active_after['id']}",
        )
    )
    a11y_report.add_flow_check(
        FlowCheckResult(
            flow_id="flow1",
            step="#status exposes live region semantics (ARIA22)",
            wcag_criteria=["SC 4.1.3 (ARIA22)"],
            status="passed" if live_info["isLive"] else "failed",
            details=f"role={live_info['role']!r}, aria-live={live_info['ariaLive']!r}, text={live_info['text']!r}",
        )
    )

    assert focus_kept, f"Parse did not transfer focus to the result heading: {active_after}"
    assert live_info["isLive"] and live_info["text"], "#status must announce the parse result"


def test_flow2_keyboard_preview_playback_and_exit(
    page: Page,
    offline_web_server: str,
    a11y_report: WebA11yReportCollector,
) -> None:
    """Verify the named preview, its keyboard toggle, and the route back to download."""
    _parse_via_ui(page, offline_web_server, "https://example.com/video/ok")
    page.wait_for_selector("#result:not([hidden])")
    page.wait_for_function(
        "() => document.querySelector('#preview').readyState >= 1", timeout=5000,
    )
    assert get_accessible_name(page, "#preview")

    assert get_active_element_info(page)["id"] == "title"
    reached_toggle, toggle_path = tab_until_selector(
        page, "#togglePreview", max_tabs=15, within_selector="#result",
    )
    assert reached_toggle, f"Could not Tab to #togglePreview within #result without wrapping (visited: {toggle_path})"
    assert "BODY" not in toggle_path and "TEXTAREA#url" not in toggle_path
    page.keyboard.press("Space")
    page.wait_for_selector("#togglePreview[aria-expanded=false]")
    assert page.locator("#preview").is_hidden()
    page.keyboard.press("Space")
    page.wait_for_selector("#togglePreview[aria-expanded=true]")
    assert page.locator("#preview").is_visible()

    reached_preview, preview_path = tab_until_selector(
        page, "#preview", max_tabs=15, within_selector="#result",
    )
    assert reached_preview, f"Could not Tab to #preview within #result without wrapping (visited: {preview_path})"
    reached_dl, download_path = tab_until_selector(
        page, "#dl", max_tabs=15, within_selector="#result",
    )
    assert reached_dl, f"Keyboard trap or wrap exiting #preview to #dl (visited: {download_path})"
    reached_copy, copy_path = tab_until_selector(
        page, "#copyDirect", max_tabs=5, within_selector="#result",
    )
    a11y_report.add_flow_check(
        FlowCheckResult(
            flow_id="flow2",
            step="Operate preview toggle by keyboard and exit to download without wrapping",
            wcag_criteria=["SC 2.1.1 (G202)", "SC 2.1.2", "SC 2.4.3 (G59)", "SC 4.1.2 (ARIA14)"],
            status="passed" if (reached_toggle and reached_preview and reached_dl and reached_copy) else "failed",
            details=f"Tab path: {' -> '.join(toggle_path + preview_path + download_path + copy_path)}",
        )
    )
    assert reached_copy, f"Could not Tab from #dl to #copyDirect within #result (visited: {copy_path})"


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
    page.wait_for_selector("#dlErrorActions:not([hidden])")
    stayed_on_app = page.url.rstrip("/") == offline_web_server.rstrip("/")
    live_info = get_live_region_attributes(page, "#dlError")
    retry_focused = get_active_element_info(page)["id"] == "dlRetry"
    inline_error_ok = stayed_on_app and live_info["isLive"] and bool(live_info["text"]) and retry_focused
    a11y_report.add_flow_check(
        FlowCheckResult(
            flow_id="flow3",
            step="Download failure stays inline, announces the error, and focuses Retry",
            wcag_criteria=["SC 4.1.3 (ARIA19)", "SC 2.4.3"],
            status="passed" if inline_error_ok else "failed",
            details=f"stayed_on_app={stayed_on_app}, retry_focused={retry_focused}",
        )
    )
    assert inline_error_ok, f"Expected an announced inline error and focused Retry: {live_info}"


def test_reflow_320px_long_dynamic_text_no_horizontal_overflow(
    page: Page,
    offline_web_server: str,
    a11y_report: WebA11yReportCollector,
) -> None:
    """Verify WCAG 1.4.10 Reflow at 320x640 with long unspaced titles, filenames, and error URLs."""
    page.set_viewport_size({"width": 320, "height": 640})
    checked_states: list[str] = []

    # 1. Long unspaced parse error URL in #statusError
    _parse_via_ui(page, offline_web_server, "https://example.com/video/long-parse-error")
    page.wait_for_function("() => document.querySelector('#statusError').textContent.includes('manifest.m3u8')")
    status_err_metrics = assert_no_horizontal_overflow(
        page,
        selectors=[".card", ".status-regions", "#statusError"],
    )
    status_err_item = next(c for c in status_err_metrics["containers"] if c["selector"] == "#statusError")
    assert status_err_item["overflowX"] != "hidden"
    assert status_err_item["textOverflow"] != "ellipsis"
    checked_states.append(f"statusError(scrollWidth={status_err_metrics['docScrollWidth']})")

    # 2. Long unspaced title in #title and long unspaced filename in #dlStatus
    _parse_via_ui(page, offline_web_server, "https://example.com/video/long-title")
    page.wait_for_selector("#result:not([hidden])")
    title_metrics = assert_no_horizontal_overflow(
        page,
        selectors=["#result", ".result-header", "#title", "#info"],
    )
    title_item = next(c for c in title_metrics["containers"] if c["selector"] == "#title")
    assert title_item["overflowX"] != "hidden"
    assert title_item["textOverflow"] != "ellipsis"
    checked_states.append(f"title(scrollWidth={title_metrics['docScrollWidth']})")

    with page.expect_download(timeout=5000):
        page.click("#dl")
    page.wait_for_function("() => document.querySelector('#dlStatus').textContent.includes('准备完成')")
    dl_status_metrics = assert_no_horizontal_overflow(
        page,
        selectors=["#result", ".result-actions", "#dlStatus"],
    )
    dl_status_item = next(c for c in dl_status_metrics["containers"] if c["selector"] == "#dlStatus")
    assert dl_status_item["overflowX"] != "hidden"
    assert dl_status_item["textOverflow"] != "ellipsis"
    checked_states.append(f"dlStatus(scrollWidth={dl_status_metrics['docScrollWidth']})")

    # 3. Long unspaced upstream download error URL in #dlError
    page.route(
        "**/api/download/prepare",
        lambda route: route.fulfill(
            status=502,
            content_type="application/json",
            body=(
                '{"detail":"上游下载失败：https://storage-node-09.example.invalid/segments/'
                'unspaced_download_error_payload_0123456789abcdef0123456789abcdef/chunk_0001.ts"}'
            ),
        ),
    )
    page.click("#dl")
    page.wait_for_selector("#dlErrorActions:not([hidden])")
    page.wait_for_function("() => document.querySelector('#dlError').textContent.includes('chunk_0001.ts')")
    dl_err_metrics = assert_no_horizontal_overflow(
        page,
        selectors=["#result", "#dlErrorBox", "#dlError"],
    )
    dl_err_item = next(c for c in dl_err_metrics["containers"] if c["selector"] == "#dlError")
    assert dl_err_item["overflowX"] != "hidden"
    assert dl_err_item["textOverflow"] != "ellipsis"
    checked_states.append(f"dlError(scrollWidth={dl_err_metrics['docScrollWidth']})")
    page.unroute("**/api/download/prepare")

    a11y_report.add_flow_check(
        FlowCheckResult(
            flow_id="reflow-1.4.10",
            step="320x640 reflow wraps long unspaced titles, filenames, and error URLs without overflow",
            wcag_criteria=["SC 1.4.10 (C32, C33)"],
            status="passed",
            details=", ".join(checked_states),
        )
    )


def test_gallery_axe_wcag22_and_320px_error_reflow(
    page: Page,
    offline_web_server: str,
    a11y_report: WebA11yReportCollector,
) -> None:
    """Scan #gallery loaded/error states with axe-core WCAG 2.2 A/AA and verify 320x640 reflow."""
    import json
    from tests.test_images import PNG

    long_error_url = (
        "上游图片加载失败（HTTP 502）：https://cdn.example.invalid/"
        "very_long_unspaced_image_path_0123456789abcdefghijklmnopqrstuvwxyz/preview.png"
    )
    img_mode = {"fail": False}

    def handle_gallery(route):
        if route.request.method == "POST":
            route.fulfill(
                status=200,
                content_type="application/json",
                body=json.dumps(
                    {
                        "ok": True,
                        "media_type": "image",
                        "source": "gallery",
                        "images": [
                            {"index": 1, "download_url": "/api/images?job=a11y_gallery_1&index=1"},
                            {"index": 2, "download_url": "/api/images?job=a11y_gallery_1&index=2"},
                        ],
                    }
                ),
            )
            return
        if img_mode["fail"]:
            route.fulfill(
                status=502,
                content_type="application/json",
                body=json.dumps({"detail": long_error_url}),
            )
        else:
            route.fulfill(status=200, content_type="image/png", body=PNG)

    page.route("**/api/images*", handle_gallery)
    page.goto(offline_web_server, wait_until="networkidle")

    # 1. Loaded gallery state: axe-core WCAG 2.2 A/AA + ghost border contrast
    page.fill("#url", "https://example.com/post/gallery")
    page.click("#parseImages")
    page.wait_for_selector("#gallery:not([hidden])")
    page.wait_for_selector("#imageView:not([hidden])")
    loaded_scan = run_axe_scan(page, "gallery-loaded", collector=a11y_report)
    assert_no_unexpected_axe_violations(loaded_scan)
    next_contrast = assert_control_border_contrast(page, ["#imageNext"])
    assert not next_contrast[0]["skipped"]

    # 2. Gallery error state: axe-core WCAG 2.2 A/AA + #imageReparse border contrast
    img_mode["fail"] = True
    page.click("#imageNext")
    page.wait_for_selector("#imageErrorActions:not([hidden])")
    error_scan = run_axe_scan(page, "gallery-error", collector=a11y_report)
    assert_no_unexpected_axe_violations(error_scan)
    reparse_contrast = assert_control_border_contrast(page, ["#imagePrev", "#imageReparse"])
    for item in reparse_contrast:
        assert not item["skipped"], f"Expected {item['selector']} to be visible and checked"

    # 3. 320x640 reflow with long unspaced error text in #imageError (plus #galleryTitle/#imageStatus)
    page.set_viewport_size({"width": 320, "height": 640})
    err_metrics = assert_no_horizontal_overflow(
        page,
        selectors=["#gallery", "#galleryTitle", "#imageErrorBox", "#imageError"],
    )
    img_err_item = next(c for c in err_metrics["containers"] if c["selector"] == "#imageError")
    assert img_err_item["overflowX"] != "hidden"
    assert img_err_item["textOverflow"] != "ellipsis"

    page.evaluate(
        """() => {
            document.getElementById("galleryTitle").textContent =
                "VeryLongUnspacedGalleryTitle_0123456789abcdefghijklmnopqrstuvwxyz_0123456789";
            document.getElementById("imageStatus").textContent =
                "VeryLongUnspacedGalleryStatus_0123456789abcdefghijklmnopqrstuvwxyz_0123456789";
        }"""
    )
    text_metrics = assert_no_horizontal_overflow(
        page,
        selectors=["#gallery", "#galleryTitle", "#imageStatus"],
    )
    for sel in ("#galleryTitle", "#imageStatus"):
        item = next(c for c in text_metrics["containers"] if c["selector"] == sel)
        assert item["overflowX"] != "hidden"
        assert item["textOverflow"] != "ellipsis"

    page.unroute("**/api/images*")

    a11y_report.add_flow_check(
        FlowCheckResult(
            flow_id="gallery-a11y",
            step="Gallery loaded/error states pass axe WCAG 2.2 A/AA, border contrast, and 320x640 reflow",
            wcag_criteria=["SC 1.4.10 (C32, C33)", "SC 1.4.11 (G209)", "SC 3.3.3", "SC 4.1.3 (ARIA19, ARIA22)"],
            status="passed",
            details=(
                f"errorScrollWidth={err_metrics['docScrollWidth']}, "
                f"textScrollWidth={text_metrics['docScrollWidth']}"
            ),
        )
    )


def test_audio_result_axe_wcag22_and_320px_reflow(
    page: Page,
    offline_web_server: str,
    a11y_report: WebA11yReportCollector,
) -> None:
    """Scan #audioResult loaded/error states with axe-core WCAG 2.2 A/AA and verify 320x640 reflow."""
    import json

    long_title = (
        "VeryLongUnspacedAudioTrackTitle_0123456789abcdefghijklmnopqrstuvwxyz"
        "_ABCDEFGHIJKLMNOPQRSTUVWXYZ_9876543210_master"
    )
    long_error_url = (
        "上游音频下载失败（HTTP 502）：https://audio-edge.example.invalid/"
        "very_long_unspaced_audio_stream_0123456789abcdefghijklmnopqrstuvwxyz/track.m4a"
    )

    page.route(
        "**/api/audio",
        lambda route: route.fulfill(
            status=200,
            content_type="application/json",
            body=json.dumps(
                {
                    "ok": True,
                    "title": long_title,
                    "ext": "m4a",
                    "filesize": 1048576,
                    "extractor": "fixture",
                    "platform": "demo-audio",
                    "audio_only": True,
                    "direct_url": "https://cdn.example.invalid/audio.m4a",
                    "preview_url": "/api/preview?job=a11y_audio_1",
                    "job": "a11y_audio_1",
                }
            ),
        ),
    )
    page.route(
        "**/api/audio/download/prepare",
        lambda route: route.fulfill(
            status=502,
            content_type="application/json",
            body=json.dumps({"detail": long_error_url}),
        ),
    )

    page.goto(offline_web_server, wait_until="networkidle")

    # 1. Loaded #audioResult state: axe-core WCAG 2.2 A/AA + #audioCopyDirect border contrast
    page.fill("#url", "https://example.com/audio/sample")
    page.click("#parseAudio")
    page.wait_for_selector("#audioResult:not([hidden])")
    page.wait_for_selector("#audioCopyDirect:not([hidden])")
    loaded_scan = run_axe_scan(page, "audio-loaded", collector=a11y_report)
    assert_no_unexpected_axe_violations(loaded_scan)
    copy_contrast = assert_control_border_contrast(page, ["#audioCopyDirect"])
    assert not copy_contrast[0]["skipped"]

    # 2. Audio download error state: axe-core WCAG 2.2 A/AA + #audioDlReparse border contrast
    page.click("#audioDl")
    page.wait_for_selector("#audioDlErrorActions:not([hidden])")
    error_scan = run_axe_scan(page, "audio-error", collector=a11y_report)
    assert_no_unexpected_axe_violations(error_scan)
    reparse_contrast = assert_control_border_contrast(page, ["#audioDlReparse"])
    assert not reparse_contrast[0]["skipped"]

    # 3. 320x640 reflow with long unspaced title, info, status, and error URL
    page.set_viewport_size({"width": 320, "height": 640})
    err_metrics = assert_no_horizontal_overflow(
        page,
        selectors=["#audioResult", "#audioTitle", "#audioInfo", "#audioDlErrorBox", "#audioDlError"],
    )
    for sel in ("#audioTitle", "#audioInfo", "#audioDlError"):
        item = next(c for c in err_metrics["containers"] if c["selector"] == sel)
        assert item["overflowX"] != "hidden"
        assert item["textOverflow"] != "ellipsis"

    page.evaluate(
        """() => {
            document.getElementById("audioDlStatus").textContent =
                "已开始下载：VeryLongUnspacedAudioFilename_0123456789abcdefghijklmnopqrstuvwxyz.m4a（1.0 MB）";
        }"""
    )
    status_metrics = assert_no_horizontal_overflow(
        page,
        selectors=["#audioResult", "#audioDlStatus"],
    )
    status_item = next(c for c in status_metrics["containers"] if c["selector"] == "#audioDlStatus")
    assert status_item["overflowX"] != "hidden"
    assert status_item["textOverflow"] != "ellipsis"

    page.unroute("**/api/audio/download/prepare")
    page.unroute("**/api/audio")

    a11y_report.add_flow_check(
        FlowCheckResult(
            flow_id="audio-a11y",
            step="Audio result loaded/error states pass axe WCAG 2.2 A/AA, border contrast, and 320x640 reflow",
            wcag_criteria=["SC 1.4.10 (C32, C33)", "SC 1.4.11 (G209)", "SC 3.3.3", "SC 4.1.3 (ARIA19, ARIA22)"],
            status="passed",
            details=(
                f"errorScrollWidth={err_metrics['docScrollWidth']}, "
                f"statusScrollWidth={status_metrics['docScrollWidth']}"
            ),
        )
    )


