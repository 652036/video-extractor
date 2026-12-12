"""Accessibility tests for web UI, preview controls, live regions, and download prepare flow."""

from __future__ import annotations

from html.parser import HTMLParser
import json
from pathlib import Path
import re
import shutil
import socket
import threading
import time

from fastapi.testclient import TestClient
import pytest
import uvicorn

from app.main import app


ROOT = Path(__file__).resolve().parent.parent
INDEX_HTML = ROOT / "static" / "index.html"
STYLES_CSS = ROOT / "static" / "styles.css"
APP_JS = ROOT / "static" / "app.js"


class _TagCollector(HTMLParser):
    def __init__(self) -> None:
        super().__init__()
        self.by_id: dict[str, tuple[str, dict[str, str | None]]] = {}
        self.tags: list[tuple[str, dict[str, str | None]]] = []

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        attr_map = dict(attrs)
        self.tags.append((tag, attr_map))
        if "id" in attr_map and attr_map["id"]:
            self.by_id[attr_map["id"]] = (tag, attr_map)


def _parse_index() -> _TagCollector:
    parser = _TagCollector()
    parser.feed(INDEX_HTML.read_text(encoding="utf-8"))
    return parser


def test_static_html_accessibility_markup():
    parsed = _parse_index()

    # Eyebrow has lang="en"
    eyebrows = [attrs for tag, attrs in parsed.tags if tag == "p" and attrs.get("class") == "eyebrow"]
    assert eyebrows and eyebrows[0].get("lang") == "en"

    # URL input has aria-required="true"
    tag, url_attrs = parsed.by_id["url"]
    assert tag == "textarea"
    assert url_attrs.get("aria-required") == "true"

    # Mounted polite/assertive live regions without hidden attribute
    _, status_attrs = parsed.by_id["status"]
    assert status_attrs.get("role") == "status"
    assert status_attrs.get("aria-live") == "polite"
    assert status_attrs.get("aria-atomic") == "true"
    assert "hidden" not in status_attrs

    _, err_attrs = parsed.by_id["statusError"]
    assert err_attrs.get("role") == "alert"
    assert err_attrs.get("aria-atomic") == "true"
    assert "hidden" not in err_attrs

    # Preview controls and live status
    toggle_tag, toggle_attrs = parsed.by_id["togglePreview"]
    assert toggle_tag == "button"
    assert toggle_attrs.get("type") == "button"
    assert toggle_attrs.get("aria-controls") == "preview"
    assert toggle_attrs.get("aria-expanded") == "true"
    assert "hidden" in toggle_attrs

    preview_tag, preview_attrs = parsed.by_id["preview"]
    assert preview_tag == "video"
    assert preview_attrs.get("aria-label") == "视频预览"
    assert "hidden" in preview_attrs

    _, hint_attrs = parsed.by_id["previewHint"]
    assert hint_attrs.get("role") == "status"
    assert hint_attrs.get("aria-live") == "polite"
    assert hint_attrs.get("aria-atomic") == "true"
    assert "hidden" not in hint_attrs

    # Title focus target and native download button (no href="#" placeholder)
    title_tag, title_attrs = parsed.by_id["title"]
    assert title_tag == "h2"
    assert title_attrs.get("tabindex") == "-1"

    dl_tag, dl_attrs = parsed.by_id["dl"]
    assert dl_tag == "button"
    assert dl_attrs.get("type") == "button"
    assert "href" not in dl_attrs

    # Download live regions & recovery buttons
    _, dl_status_attrs = parsed.by_id["dlStatus"]
    assert dl_status_attrs.get("role") == "status"
    assert dl_status_attrs.get("aria-live") == "polite"
    assert "hidden" not in dl_status_attrs

    _, dl_err_attrs = parsed.by_id["dlError"]
    assert dl_err_attrs.get("role") == "alert"
    assert "hidden" not in dl_err_attrs

    assert parsed.by_id["dlReparse"][0] == "button"
    assert parsed.by_id["dlRetry"][0] == "button"


def test_static_css_hidden_focus_and_contrast_tokens():
    css = STYLES_CSS.read_text(encoding="utf-8")
    assert "color-scheme: dark;" in css
    assert "[hidden] { display: none !important; }" in css
    assert ":focus-visible" in css
    assert "video#preview:focus-visible" in css
    assert "button[aria-disabled=\"true\"]" in css
    assert "textarea[aria-invalid=\"true\"]" in css
    assert re.search(r"\.engines\s+li\.off\s*\{[^}]*color:\s*var\(--muted\)[^}]*border-style:\s*dashed", css)
    assert "#64748b" not in css


def test_index_route_serves_updated_html():
    with TestClient(app) as client:
        resp = client.get("/")
    assert resp.status_code == 200
    assert 'lang="en">PUBLIC UGC ONLY</p>' in resp.text
    assert 'id="togglePreview"' in resp.text
    assert '<button id="dl" type="button" class="primary">' in resp.text


def _find_chromium_executable() -> str | None:
    for candidate in ("/usr/bin/google-chrome", "/usr/bin/chromium", "/usr/bin/chromium-browser"):
        if Path(candidate).is_file():
            return candidate
    return shutil.which("google-chrome") or shutil.which("chromium")


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


@pytest.fixture(scope="module")
def live_server_url():
    port = _free_port()
    config = uvicorn.Config(app, host="127.0.0.1", port=port, log_level="error")
    server = uvicorn.Server(config)
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    deadline = time.time() + 10.0
    while not server.started and time.time() < deadline:
        time.sleep(0.05)
    assert server.started
    yield f"http://127.0.0.1:{port}"
    server.should_exit = True
    thread.join(timeout=5.0)


def _launch_browser(playwright):
    exe = _find_chromium_executable()
    if exe:
        return playwright.chromium.launch(executable_path=exe, headless=True, args=["--no-sandbox"])
    return playwright.chromium.launch(headless=True, args=["--no-sandbox"])


def test_stale_download_prepare_cannot_download_after_reparse(live_server_url: str):
    playwright_sync = pytest.importorskip("playwright.sync_api")
    if _find_chromium_executable() is None:
        pytest.skip("No Chromium binary available in this environment")

    with playwright_sync.sync_playwright() as playwright:
        with _launch_browser(playwright) as browser:
            page = browser.new_page()
            page.route("**/api/health", lambda route: route.fulfill(json={"engines": []}))

            def parse_job(route):
                identifier = route.request.post_data_json["url"].rsplit("/", 1)[1]
                route.fulfill(json={"ok": True, "title": identifier, "job": identifier, "preview_available": False})

            page.route("**/api/parse", parse_job)
            page.add_init_script("""
                window.waiting = [];
                window.saved = [];
                const originalClick = HTMLAnchorElement.prototype.click;
                HTMLAnchorElement.prototype.click = function () {
                    if (this.hasAttribute('download')) window.saved.push(this.getAttribute('href'));
                    else originalClick.call(this);
                };
                const originalFetch = window.fetch.bind(window);
                window.fetch = (url, args) => {
                    if (url !== '/api/download/prepare') return originalFetch(url, args);
                    const { job } = JSON.parse(args.body);
                    return new Promise((resolve) => {
                        window.waiting.push(() => resolve(new Response(JSON.stringify({
                            ok: true, download_url: '/api/download?job=' + job,
                        }), { headers: { 'Content-Type': 'application/json' } })));
                    });
                };
            """)
            page.goto(live_server_url)
            for index, job in enumerate(("old_job_1", "new_job_2"), start=1):
                page.locator("#url").fill(f"https://www.douyin.com/video/{job}")
                page.locator("#parse").click()
                playwright_sync.expect(page.locator("#title")).to_have_text(job)
                page.locator("#dl").click()
                page.wait_for_function("count => window.waiting.length === count", arg=index)

            page.evaluate("async () => { window.waiting[0](); await new Promise(requestAnimationFrame); }")
            assert page.evaluate("window.saved") == []
            playwright_sync.expect(page.locator("#dl")).to_have_attribute("aria-busy", "true")

            page.locator("#url").focus()
            page.evaluate("window.waiting[1]()")
            page.wait_for_function("window.saved.length === 1")
            assert page.evaluate("window.saved") == ["/api/download?job=new_job_2"]
            playwright_sync.expect(page.locator("#url")).to_be_focused()


def test_browser_a11y_flows_end_to_end(live_server_url: str):
    playwright_sync = pytest.importorskip("playwright.sync_api")
    if _find_chromium_executable() is None:
        pytest.skip("No Chromium binary available in this environment")

    with playwright_sync.sync_playwright() as p:
        try:
            browser = _launch_browser(p)
        except Exception as exc:
            pytest.skip(f"Chromium could not launch: {exc}")

        try:
            context = browser.new_context(viewport={"width": 1280, "height": 800})
            page = context.new_page()

            # Mock /api/health with both installed and unavailable engines
            page.route(
                "**/api/health",
                lambda route: route.fulfill(
                    status=200,
                    content_type="application/json",
                    body=json.dumps({
                        "ok": True,
                        "ffmpeg": True,
                        "engines": [
                            {"name": "yt-dlp", "version": "2026.07.04", "available": True},
                            {"name": "lux", "version": None, "available": False},
                        ],
                        "cookies": {"file_configured": False, "browser_configured": False},
                    }),
                ),
            )

            page.goto(live_server_url, wait_until="networkidle")

            # 1. Initial load: #result and #copyDirect hidden; .eyebrow has lang="en"; Tab order skips #result
            initial = page.evaluate(
                """() => ({
                    resultDisplay: getComputedStyle(document.getElementById("result")).display,
                    copyDisplay: getComputedStyle(document.getElementById("copyDirect")).display,
                    eyebrowLang: document.querySelector(".eyebrow").getAttribute("lang"),
                    offStyle: (() => {
                        const off = document.querySelector(".engines li.off");
                        const cs = getComputedStyle(off);
                        return { color: cs.color, borderStyle: cs.borderTopStyle };
                    })(),
                })"""
            )
            assert initial["resultDisplay"] == "none"
            assert initial["copyDisplay"] == "none"
            assert initial["eyebrowLang"] == "en"
            assert initial["offStyle"]["color"] == "rgb(147, 160, 184)"  # #93a0b8
            assert initial["offStyle"]["borderStyle"] == "dashed"

            # Verify Tab traversal on initial load visits only #url, summary, #clear, #paste, #parse
            visited = []
            for _ in range(10):
                page.keyboard.press("Tab")
                active = page.evaluate(
                    """() => {
                        const el = document.activeElement;
                        if (!el || el === document.body) return "BODY";
                        return el.id ? "#" + el.id : el.tagName.toLowerCase();
                    }"""
                )
                if active == "BODY" or (visited and active == visited[0]):
                    break
                visited.append(active)
            assert visited == ["#url", "summary", "#clear", "#paste", "#parse"]

            # 2. Empty submit sets aria-invalid & aria-describedby, moves focus to #url, announces in role="alert"
            page.locator("#parse").focus()
            page.keyboard.press("Enter")
            err_state = page.evaluate(
                """() => ({
                    activeId: document.activeElement.id,
                    invalid: document.getElementById("url").getAttribute("aria-invalid"),
                    describedBy: document.getElementById("url").getAttribute("aria-describedby"),
                    alertText: document.getElementById("statusError").textContent,
                    alertRole: document.getElementById("statusError").getAttribute("role"),
                })"""
            )
            assert err_state["activeId"] == "url"
            assert err_state["invalid"] == "true"
            assert err_state["describedBy"] == "statusError"
            assert err_state["alertRole"] == "alert"
            assert "请先粘贴链接或分享口令" in err_state["alertText"]

            # Typing clears aria-invalid and aria-describedby
            page.locator("#url").fill("https://www.douyin.com/video/1234567890")
            assert page.locator("#url").get_attribute("aria-invalid") is None
            assert page.locator("#url").get_attribute("aria-describedby") is None

            # 3. Parse flow: keeps focus on #parse while in-flight, moves focus to #title on success
            # Return a minimal MP4 header with 206 Partial Content so Chromium does not trigger onerror
            minimal_mp4_chunk = b"\x00\x00\x00\x18ftypmp42\x00\x00\x00\x00mp42isom" + b"\x00" * 64
            page.route(
                "**/api/preview*",
                lambda route: route.fulfill(
                    status=206,
                    headers={
                        "Content-Type": "video/mp4",
                        "Content-Range": f"bytes 0-{len(minimal_mp4_chunk) - 1}/1048576",
                        "Accept-Ranges": "bytes",
                    },
                    body=minimal_mp4_chunk,
                ),
            )
            page.evaluate(
                """() => {
                    window.__parseCalls = 0;
                    const origFetch = window.fetch.bind(window);
                    window.fetch = (input, init) => {
                        const url = typeof input === "string" ? input : input.url;
                        if (url.endsWith("/api/parse")) {
                            window.__parseCalls += 1;
                            return new Promise((resolve) => {
                                window.__resolveParse = () => resolve(new Response(JSON.stringify({
                                    ok: true,
                                    title: "测试公开视频",
                                    ext: "mp4",
                                    filesize: 2048000,
                                    thumbnail: "data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' width='140' height='88'%3E%3Crect width='140' height='88' fill='%231e293b'/%3E%3C/svg%3E",
                                    extractor: "share-page",
                                    platform: "douyin.com",
                                    download_url: "/api/download?job=job_12345678",
                                    direct_url: "https://cdn.example.invalid/video.mp4",
                                    preview_url: "/api/preview?job=job_12345678",
                                    preview_available: true,
                                    media_verification: "header",
                                    job: "job_12345678",
                                }), { status: 200, headers: { "Content-Type": "application/json" } }));
                            });
                        }
                        return origFetch(input, init);
                    };
                }"""
            )

            page.locator("#parse").focus()
            page.keyboard.press("Enter")
            # Check in-flight state while /api/parse Promise is pending
            page.wait_for_function("() => document.getElementById('parse').getAttribute('aria-disabled') === 'true'")
            in_flight = page.evaluate(
                """() => ({
                    activeId: document.activeElement.id,
                    ariaDisabled: document.getElementById("parse").getAttribute("aria-disabled"),
                    ariaBusy: document.getElementById("parse").getAttribute("aria-busy"),
                    statusText: document.getElementById("status").textContent,
                })"""
            )
            assert in_flight["activeId"] == "parse"
            assert in_flight["ariaDisabled"] == "true"
            assert in_flight["ariaBusy"] == "true"
            assert "正在并行解析" in in_flight["statusText"]

            # Duplicate Enter / click while in flight is ignored without dropping focus
            page.keyboard.press("Enter")
            page.locator("#parse").click(force=True)
            assert page.evaluate("() => window.__parseCalls") == 1
            assert page.evaluate("() => document.activeElement.id") == "parse"

            # Resolve /api/parse and wait for result to appear and focus to move to #title
            page.evaluate("() => window.__resolveParse()")
            page.wait_for_function("() => !document.getElementById('result').hidden")
            assert page.evaluate("() => window.__parseCalls") == 1
            after_parse = page.evaluate(
                """() => ({
                    activeId: document.activeElement.id,
                    previewLabel: document.getElementById("preview").getAttribute("aria-label"),
                    toggleHidden: document.getElementById("togglePreview").hidden,
                    toggleExpanded: document.getElementById("togglePreview").getAttribute("aria-expanded"),
                    toggleText: document.getElementById("togglePreview").textContent,
                    dlTag: document.getElementById("dl").tagName,
                })"""
            )
            assert after_parse["activeId"] == "title"
            assert after_parse["previewLabel"] == "视频预览：测试公开视频"
            assert after_parse["toggleHidden"] is False
            assert after_parse["toggleExpanded"] == "true"
            assert after_parse["toggleText"] == "收起预览"
            assert after_parse["dlTag"] == "BUTTON"

            # 4. Keyboard toggle collapse/expand preview keeps focus on #togglePreview and restores #thumb
            page.locator("#togglePreview").focus()
            page.keyboard.press("Enter")
            collapsed = page.evaluate(
                """() => ({
                    activeId: document.activeElement.id,
                    previewHidden: document.getElementById("preview").hidden,
                    thumbHidden: document.getElementById("thumb").hidden,
                    expanded: document.getElementById("togglePreview").getAttribute("aria-expanded"),
                    text: document.getElementById("togglePreview").textContent,
                })"""
            )
            assert collapsed["activeId"] == "togglePreview"
            assert collapsed["previewHidden"] is True
            assert collapsed["thumbHidden"] is False
            assert collapsed["expanded"] == "false"
            assert collapsed["text"] == "展开预览"

            page.keyboard.press("Space")
            expanded = page.evaluate(
                """() => ({
                    activeId: document.activeElement.id,
                    previewHidden: document.getElementById("preview").hidden,
                    thumbHidden: document.getElementById("thumb").hidden,
                    expanded: document.getElementById("togglePreview").getAttribute("aria-expanded"),
                    text: document.getElementById("togglePreview").textContent,
                })"""
            )
            assert expanded["activeId"] == "togglePreview"
            assert expanded["previewHidden"] is False
            assert expanded["thumbHidden"] is True
            assert expanded["expanded"] == "true"
            assert expanded["text"] == "收起预览"

            # 5. Download prepare 404 error stays on / and moves focus to #dlReparse
            page.route(
                "**/api/download/prepare",
                lambda route: route.fulfill(
                    status=404,
                    content_type="application/json",
                    body=json.dumps({"detail": "任务不存在或已过期，请重新解析"}),
                ),
            )
            page.locator("#dl").focus()
            page.keyboard.press("Enter")
            page.wait_for_function("() => document.getElementById('dlError').textContent.length > 0")
            dl_err = page.evaluate(
                """() => ({
                    pathname: location.pathname,
                    hasMain: Boolean(document.querySelector("main")),
                    activeId: document.activeElement.id,
                    errText: document.getElementById("dlError").textContent,
                    errRole: document.getElementById("dlError").getAttribute("role"),
                    actionsHidden: document.getElementById("dlErrorActions").hidden,
                })"""
            )
            assert dl_err["pathname"] == "/"
            assert dl_err["hasMain"] is True
            assert dl_err["activeId"] == "dlReparse"
            assert dl_err["errRole"] == "alert"
            assert "重新解析" in dl_err["errText"]
            assert dl_err["actionsHidden"] is False

            # Tab moves cleanly from #dlReparse to #dlRetry
            page.keyboard.press("Tab")
            assert page.evaluate("() => document.activeElement.id") == "dlRetry"

            # 6. Download prepare success announces in #dlStatus and keeps / and <main> intact
            page.unroute("**/api/download/prepare")
            page.route(
                "**/api/download/prepare",
                lambda route: route.fulfill(
                    status=200,
                    content_type="application/json",
                    body=json.dumps({
                        "ok": True,
                        "download_url": "/api/download?job=job_12345678",
                        "filename": "测试公开视频.mp4",
                        "filesize": 2048000,
                    }),
                ),
            )
            page.route(
                "**/api/download?*",
                lambda route: route.fulfill(
                    status=200,
                    headers={
                        "Content-Disposition": "attachment; filename=\"video.mp4\"",
                        "Content-Type": "video/mp4",
                    },
                    body=b"\x00\x00\x00\x18ftypisom",
                ),
            )
            page.locator("#dl").focus()
            page.keyboard.press("Enter")
            page.wait_for_function("() => document.getElementById('dlStatus').textContent.includes('准备完成')")
            dl_ok = page.evaluate(
                """() => ({
                    pathname: location.pathname,
                    hasMain: Boolean(document.querySelector("main")),
                    activeId: document.activeElement.id,
                    statusText: document.getElementById("dlStatus").textContent,
                    errorText: document.getElementById("dlError").textContent,
                })"""
            )
            assert dl_ok["pathname"] == "/"
            assert dl_ok["hasMain"] is True
            assert dl_ok["activeId"] == "dl"
            assert "准备完成" in dl_ok["statusText"]
            assert dl_ok["errorText"] == ""
        finally:
            browser.close()
