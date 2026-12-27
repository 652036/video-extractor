"""Accessibility tests for web UI, preview controls, live regions, and download prepare flow."""

from __future__ import annotations

from html.parser import HTMLParser
import json
from pathlib import Path
import re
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

    # Gallery live regions & error recovery controls
    _, img_status_attrs = parsed.by_id["imageStatus"]
    assert img_status_attrs.get("role") == "status"
    assert img_status_attrs.get("aria-live") == "polite"
    assert img_status_attrs.get("aria-atomic") == "true"
    assert "hidden" not in img_status_attrs

    _, img_err_box_attrs = parsed.by_id["imageErrorBox"]
    assert "dl-error" in (img_err_box_attrs.get("class") or "").split()
    assert "hidden" not in img_err_box_attrs

    _, img_err_attrs = parsed.by_id["imageError"]
    assert img_err_attrs.get("role") == "alert"
    assert img_err_attrs.get("aria-live") == "assertive"
    assert img_err_attrs.get("aria-atomic") == "true"
    assert "hidden" not in img_err_attrs

    _, img_err_actions_attrs = parsed.by_id["imageErrorActions"]
    assert "hidden" in img_err_actions_attrs

    img_retry_tag, img_retry_attrs = parsed.by_id["imageRetry"]
    assert img_retry_tag == "button"
    assert img_retry_attrs.get("type") == "button"

    img_reparse_tag, img_reparse_attrs = parsed.by_id["imageReparse"]
    assert img_reparse_tag == "button"
    assert img_reparse_attrs.get("type") == "button"

    # Audio result live regions & error recovery controls
    audio_title_tag, audio_title_attrs = parsed.by_id["audioTitle"]
    assert audio_title_tag == "h2"
    assert audio_title_attrs.get("tabindex") == "-1"

    audio_preview_tag, audio_preview_attrs = parsed.by_id["audioPreview"]
    assert audio_preview_tag == "audio"
    assert audio_preview_attrs.get("aria-label") == "音频预览"
    assert "hidden" in audio_preview_attrs

    _, audio_hint_attrs = parsed.by_id["audioPreviewHint"]
    assert audio_hint_attrs.get("role") == "status"
    assert audio_hint_attrs.get("aria-live") == "polite"
    assert audio_hint_attrs.get("aria-atomic") == "true"
    assert "hidden" not in audio_hint_attrs

    _, audio_dl_status_attrs = parsed.by_id["audioDlStatus"]
    assert audio_dl_status_attrs.get("role") == "status"
    assert audio_dl_status_attrs.get("aria-live") == "polite"
    assert "hidden" not in audio_dl_status_attrs

    _, audio_dl_err_attrs = parsed.by_id["audioDlError"]
    assert audio_dl_err_attrs.get("role") == "alert"
    assert "hidden" not in audio_dl_err_attrs

    _, audio_dl_err_actions_attrs = parsed.by_id["audioDlErrorActions"]
    assert "hidden" in audio_dl_err_actions_attrs

    audio_retry_tag, audio_retry_attrs = parsed.by_id["audioDlRetry"]
    assert audio_retry_tag == "button"
    assert audio_retry_attrs.get("type") == "button"

    audio_reparse_tag, audio_reparse_attrs = parsed.by_id["audioDlReparse"]
    assert audio_reparse_tag == "button"
    assert audio_reparse_attrs.get("type") == "button"

    # DOM order inside #result, #audioResult, and #gallery
    ordered_ids = [attrs["id"] for _, attrs in parsed.tags if attrs.get("id")]
    assert ordered_ids.index("title") < ordered_ids.index("togglePreview")
    assert ordered_ids.index("togglePreview") < ordered_ids.index("preview")
    assert ordered_ids.index("preview") < ordered_ids.index("dl")
    assert ordered_ids.index("dl") < ordered_ids.index("copyDirect")
    assert ordered_ids.index("audioTitle") < ordered_ids.index("audioPreview")
    assert ordered_ids.index("audioPreview") < ordered_ids.index("audioDl")
    assert ordered_ids.index("audioDl") < ordered_ids.index("audioDlError")
    assert ordered_ids.index("audioDlError") < ordered_ids.index("audioDlRetry")
    assert ordered_ids.index("audioDlRetry") < ordered_ids.index("audioDlReparse")
    assert ordered_ids.index("galleryTitle") < ordered_ids.index("imageStatus")
    assert ordered_ids.index("imageStatus") < ordered_ids.index("imageError")
    assert ordered_ids.index("imageError") < ordered_ids.index("imageRetry")
    assert ordered_ids.index("imageRetry") < ordered_ids.index("imageReparse")


def test_static_css_hidden_focus_and_contrast_tokens():
    css = STYLES_CSS.read_text(encoding="utf-8")
    assert "color-scheme: dark;" in css
    assert "[hidden] { display: none !important; }" in css
    assert ":focus-visible" in css
    assert "#audioTitle:focus-visible" in css
    assert "video#preview:focus-visible" in css
    assert "audio#audioPreview:focus-visible" in css
    assert "button[aria-disabled=\"true\"]" in css
    assert "textarea[aria-invalid=\"true\"]" in css
    assert re.search(r"textarea::placeholder\s*\{[^}]*color:\s*var\(--muted\)[^}]*opacity:\s*1", css)
    assert re.search(r"\.engines\s+li\.off\s*\{[^}]*color:\s*var\(--muted\)[^}]*border-style:\s*dashed", css)
    assert "#64748b" not in css
    assert "minmax(0, 1fr)" in css
    assert "overflow-wrap: anywhere" in css
    assert "#galleryTitle" in css
    assert "#imageStatus" in css
    assert "#imageError" in css


def test_index_route_serves_updated_html():
    with TestClient(app) as client:
        resp = client.get("/")
    assert resp.status_code == 200
    assert 'lang="en">PUBLIC UGC ONLY</p>' in resp.text
    assert 'id="togglePreview"' in resp.text
    assert '<button id="dl" type="button" class="primary">' in resp.text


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


@pytest.mark.web_a11y
def test_stale_download_prepare_cannot_download_after_reparse(page, live_server_url: str):
    from playwright import sync_api as playwright_sync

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
    page.wait_for_function("() => window.saved.length === 1")
    assert page.evaluate("window.saved") == ["/api/download?job=new_job_2"]
    playwright_sync.expect(page.locator("#url")).to_be_focused()


@pytest.mark.web_a11y
def test_browser_a11y_flows_end_to_end(page, live_server_url: str):
    from playwright import sync_api as playwright_sync

    page.set_viewport_size({"width": 1280, "height": 800})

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

    # Verify Tab traversal on initial load visits only #url, summary, #clear, #paste, #parse, #parseAudio, #parseImages, #audioFormat
    visited = []
    for _ in range(12):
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
    assert visited == ["#url", "summary", "#clear", "#paste", "#parse", "#parseAudio", "#parseImages", "#audioFormat"]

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
    # Use decodable media so focus assertions never race a spontaneous decoder error.
    page.route(
        "**/api/preview*",
        lambda route: route.fulfill(path=ROOT / "tests" / "fixtures" / "sample.webm", content_type="video/webm"),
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

    # 4. Forward Tab from #title reaches #togglePreview without wrapping, and collapsing moves Tab to #dl
    from tests.a11y_helpers import tab_until_selector

    reached_toggle, toggle_path = tab_until_selector(
        page, "#togglePreview", max_tabs=5, within_selector="#result",
    )
    assert reached_toggle, f"Expected forward Tab from #title to #togglePreview inside #result: {toggle_path}"
    assert toggle_path == ["BUTTON#togglePreview"]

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

    # With preview collapsed, Tab moves directly from #togglePreview to #dl
    reached_dl_collapsed, dl_collapsed_path = tab_until_selector(
        page, "#dl", max_tabs=3, within_selector="#result",
    )
    assert reached_dl_collapsed, f"Expected Tab from collapsed #togglePreview to reach #dl: {dl_collapsed_path}"
    assert dl_collapsed_path == ["BUTTON#dl"]

    page.locator("#togglePreview").focus()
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

    # With preview expanded, forward Tab visits #preview -> #dl -> #copyDirect without leaving #result
    reached_preview, preview_path = tab_until_selector(
        page, "#preview", max_tabs=5, within_selector="#result",
    )
    assert reached_preview, f"Expected Tab from #togglePreview to reach #preview inside #result: {preview_path}"
    reached_dl, dl_path = tab_until_selector(
        page, "#dl", max_tabs=15, within_selector="#result",
    )
    assert reached_dl, f"Expected Tab from #preview to reach #dl inside #result: {dl_path}"
    reached_copy, copy_path = tab_until_selector(
        page, "#copyDirect", max_tabs=5, within_selector="#result",
    )
    assert reached_copy, f"Expected Tab from #dl to reach #copyDirect inside #result: {copy_path}"
    assert copy_path == ["BUTTON#copyDirect"]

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


@pytest.mark.web_a11y
def test_unavailable_preview_reveals_result_before_live_hint_and_cancels_stale_reparse(
    page,
    live_server_url: str,
):
    from tests.a11y_helpers import get_live_region_attributes

    page.route("**/api/health", lambda route: route.fulfill(json={"engines": []}))
    page.route(
        "**/api/parse",
        lambda route: route.fulfill(
            status=200,
            content_type="application/json",
            body=json.dumps(
                {
                    "ok": True,
                    "title": "无预览分片视频",
                    "ext": "mp4",
                    "filesize": 1024000,
                    "thumbnail": None,
                    "extractor": "yt-dlp",
                    "platform": "bilibili.com",
                    "preview_available": False,
                    "media_warning": "当前格式需要分片合并",
                    "media_verification": "manifest",
                    "job": "job_nopreview_1",
                }
            ),
        ),
    )

    page.goto(live_server_url, wait_until="networkidle")

    # Record the exact order of #result becoming visible vs #previewHint text mutating
    page.evaluate(
        """() => {
            window.__a11yEvents = [];
            const resultEl = document.getElementById("result");
            const hintEl = document.getElementById("previewHint");
            new MutationObserver(() => {
                if (!resultEl.hidden) {
                    window.__a11yEvents.push({
                        kind: "result-visible",
                        hintText: hintEl.textContent,
                    });
                }
            }).observe(resultEl, { attributes: true, attributeFilter: ["hidden"] });
            new MutationObserver(() => {
                const text = (hintEl.textContent || "").trim();
                if (text) {
                    window.__a11yEvents.push({
                        kind: "preview-hint-text",
                        resultHidden: resultEl.hidden,
                        hintText: text,
                    });
                }
            }).observe(hintEl, { childList: true, characterData: true, subtree: true });
        }"""
    )

    page.locator("#url").fill("https://www.bilibili.com/video/BV1test")
    page.locator("#parse").click()
    page.wait_for_function("() => document.getElementById('previewHint').textContent.trim().length > 0")

    events = page.evaluate("() => window.__a11yEvents")
    kinds = [e["kind"] for e in events]
    assert "result-visible" in kinds and "preview-hint-text" in kinds, f"Unexpected events: {events}"
    assert kinds.index("result-visible") < kinds.index("preview-hint-text"), (
        f"#result must become visible before #previewHint mutates: {events}"
    )
    reveal_event = next(e for e in events if e["kind"] == "result-visible")
    hint_event = next(e for e in events if e["kind"] == "preview-hint-text")
    assert reveal_event["hintText"] == ""
    assert hint_event["resultHidden"] is False

    assert page.evaluate("() => document.activeElement.id") == "title"
    live_info = get_live_region_attributes(page, "#previewHint")
    assert live_info["isLive"] is True
    assert live_info["hidden"] is False
    assert live_info["role"] == "status"
    assert live_info["ariaLive"] == "polite"
    assert live_info["ariaAtomic"] == "true"
    assert "当前格式需要分片合并" in live_info["text"]

    # Rapid re-parse while a deferred #previewHint frame is pending must not leak the stale warning
    page.unroute("**/api/parse")
    parse_responses = [
        {
            "ok": True,
            "title": "旧解析视频",
            "ext": "mp4",
            "filesize": 1024,
            "extractor": "yt-dlp",
            "platform": "demo",
            "preview_available": False,
            "media_warning": "旧解析提示不应泄漏",
            "job": "job_stale_1",
        },
        {
            "ok": True,
            "title": "新解析视频",
            "ext": "mp4",
            "filesize": 2048,
            "extractor": "share-page",
            "platform": "demo",
            "preview_url": "/api/preview?job=job_fresh_2",
            "preview_available": True,
            "job": "job_fresh_2",
        },
    ]

    def next_parse_response(route):
        payload = parse_responses.pop(0)
        route.fulfill(status=200, content_type="application/json", body=json.dumps(payload))

    page.route("**/api/parse", next_parse_response)
    page.route(
        "**/api/preview*",
        lambda route: route.fulfill(path=ROOT / "tests" / "fixtures" / "sample.webm", content_type="video/webm"),
    )

    # Queue rAF callbacks manually so we can trigger the second parse before the first rAF fires
    page.evaluate(
        """() => {
            window.__pendingRafs = [];
            window.__origRaf = window.requestAnimationFrame.bind(window);
            window.requestAnimationFrame = (cb) => {
                window.__pendingRafs.push(cb);
                return window.__pendingRafs.length;
            };
        }"""
    )

    page.locator("#url").fill("https://example.com/video/stale")
    page.locator("#parse").click()
    page.wait_for_function("() => document.getElementById('title').textContent === '旧解析视频'")
    assert page.evaluate("() => window.__pendingRafs.length") >= 1
    assert page.locator("#previewHint").text_content() == ""

    # Immediately trigger the second parse before flushing the pending rAF from the first parse
    page.locator("#url").fill("https://example.com/video/fresh")
    page.locator("#parse").click()
    page.wait_for_function("() => document.getElementById('title').textContent === '新解析视频'")

    # Flush all queued rAF callbacks (including the stale one from the first parse)
    page.evaluate(
        """() => {
            const cbs = window.__pendingRafs.splice(0);
            for (const cb of cbs) cb(performance.now());
            window.requestAnimationFrame = window.__origRaf;
        }"""
    )

    assert page.locator("#title").text_content() == "新解析视频"
    assert page.locator("#previewHint").text_content() == ""


@pytest.mark.web_a11y
def test_preview_error_relocates_focus_without_stealing_elsewhere(page, live_server_url: str):
    page.route("**/api/health", lambda route: route.fulfill(json={"engines": []}))

    page.route(
        "**/api/preview*",
        lambda route: route.fulfill(path=ROOT / "tests" / "fixtures" / "sample.webm", content_type="video/webm"),
    )

    thumb_uri = (
        "data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' width='140' height='88'%3E"
        "%3Crect width='140' height='88' fill='%231e293b'/%3E%3C/svg%3E"
    )
    parse_seq = {"n": 0}

    def fulfill_parse(route):
        parse_seq["n"] += 1
        job = f"job_preview_err_{parse_seq['n']}"
        route.fulfill(
            status=200,
            content_type="application/json",
            body=json.dumps(
                {
                    "ok": True,
                    "title": f"预览出错视频 {parse_seq['n']}",
                    "ext": "mp4",
                    "filesize": 1024000,
                    "thumbnail": thumb_uri,
                    "extractor": "share-page",
                    "platform": "douyin.com",
                    "preview_url": f"/api/preview?job={job}",
                    "preview_available": True,
                    "media_verification": "header",
                    "job": job,
                }
            ),
        )

    page.route("**/api/parse", fulfill_parse)
    page.goto(live_server_url, wait_until="networkidle")

    def run_parse(idx: int) -> None:
        page.locator("#url").fill(f"https://www.douyin.com/video/9000{idx}")
        page.locator("#parse").click()
        page.wait_for_function(
            "expected => document.getElementById('title').textContent === expected && !document.getElementById('preview').hidden",
            arg=f"预览出错视频 {idx}",
        )

    # 1. Focus on #togglePreview moves to #dl when preview errors
    run_parse(1)
    page.locator("#togglePreview").focus()
    assert page.evaluate("() => document.activeElement.id") == "togglePreview"
    page.evaluate("() => document.getElementById('preview').dispatchEvent(new Event('error'))")
    after_toggle_err = page.evaluate(
        """() => ({
            activeId: document.activeElement.id,
            previewHidden: document.getElementById("preview").hidden,
            toggleHidden: document.getElementById("togglePreview").hidden,
            thumbHidden: document.getElementById("thumb").hidden,
            hintText: document.getElementById("previewHint").textContent,
        })"""
    )
    assert after_toggle_err["activeId"] == "dl"
    assert after_toggle_err["previewHidden"] is True
    assert after_toggle_err["toggleHidden"] is True
    assert after_toggle_err["thumbHidden"] is False
    assert "无法预览" in after_toggle_err["hintText"]

    # 2. Focus on #preview moves to #dl when preview errors
    run_parse(2)
    page.locator("#preview").focus()
    assert page.evaluate("() => document.activeElement.id") == "preview"
    page.evaluate("() => document.getElementById('preview').dispatchEvent(new Event('error'))")
    assert page.evaluate("() => document.activeElement.id") == "dl"

    # 3. Fallback to #title when #dl is hidden
    run_parse(3)
    page.evaluate("() => { document.getElementById('dl').hidden = true; }")
    page.locator("#togglePreview").focus()
    page.evaluate("() => document.getElementById('preview').dispatchEvent(new Event('error'))")
    assert page.evaluate("() => document.activeElement.id") == "title"
    page.evaluate("() => { document.getElementById('dl').hidden = false; }")

    # 4. Do not steal focus when activeElement is outside #preview and #togglePreview
    run_parse(4)
    page.locator("#url").focus()
    assert page.evaluate("() => document.activeElement.id") == "url"
    page.evaluate("() => document.getElementById('preview').dispatchEvent(new Event('error'))")
    assert page.evaluate("() => document.activeElement.id") == "url"

    # 5. Do not relocate focus when #result is already hidden
    run_parse(5)
    page.locator("#togglePreview").focus()
    page.evaluate(
        """() => {
            document.getElementById("result").hidden = true;
            document.getElementById("preview").dispatchEvent(new Event("error"));
        }"""
    )
    assert page.evaluate("() => document.activeElement.id") not in {"dl", "title"}


@pytest.mark.web_a11y
def test_paste_button_announces_all_clipboard_outcomes(page, live_server_url: str):
    page.route("**/api/health", lambda route: route.fulfill(json={"engines": []}))
    page.goto(live_server_url, wait_until="networkidle")

    # 1. Non-empty clipboard populates #url and announces ok status in #status
    page.evaluate(
        """() => {
            Object.defineProperty(navigator, "clipboard", {
                configurable: true,
                value: {
                    readText: () => Promise.resolve("https://v.douyin.com/clip123/"),
                },
            });
        }"""
    )
    page.locator("#paste").click()
    page.wait_for_function("() => document.getElementById('status').textContent === '已粘贴剪贴板内容'")
    ok_state = page.evaluate(
        """() => ({
            urlValue: document.getElementById("url").value,
            statusClass: document.getElementById("status").className,
            statusText: document.getElementById("status").textContent,
            errorText: document.getElementById("statusError").textContent,
        })"""
    )
    assert ok_state["urlValue"] == "https://v.douyin.com/clip123/"
    assert ok_state["statusClass"] == "status ok"
    assert ok_state["statusText"] == "已粘贴剪贴板内容"
    assert ok_state["errorText"] == ""

    # 2. Empty/whitespace clipboard preserves existing #url input and announces info status
    page.evaluate(
        """() => {
            Object.defineProperty(navigator, "clipboard", {
                configurable: true,
                value: {
                    readText: () => Promise.resolve("   \\n\\t  "),
                },
            });
        }"""
    )
    page.locator("#paste").click()
    page.wait_for_function("() => document.getElementById('status').textContent === '剪贴板为空'")
    empty_state = page.evaluate(
        """() => ({
            urlValue: document.getElementById("url").value,
            statusClass: document.getElementById("status").className,
            statusText: document.getElementById("status").textContent,
            errorText: document.getElementById("statusError").textContent,
        })"""
    )
    assert empty_state["urlValue"] == "https://v.douyin.com/clip123/"
    assert empty_state["statusClass"] == "status"
    assert empty_state["statusText"] == "剪贴板为空"
    assert empty_state["errorText"] == ""

    # 3. Permission denial announces assertive error in #statusError and focuses #url
    page.evaluate(
        """() => {
            Object.defineProperty(navigator, "clipboard", {
                configurable: true,
                value: {
                    readText: () => Promise.reject(new DOMException("Permission denied", "NotAllowedError")),
                },
            });
        }"""
    )
    page.locator("#paste").focus()
    page.locator("#paste").click()
    page.wait_for_function("() => document.getElementById('statusError').textContent === '无法读取剪贴板，请手动粘贴'")
    err_state = page.evaluate(
        """() => ({
            activeId: document.activeElement.id,
            statusText: document.getElementById("status").textContent,
            errorText: document.getElementById("statusError").textContent,
            errorRole: document.getElementById("statusError").getAttribute("role"),
        })"""
    )
    assert err_state["activeId"] == "url"
    assert err_state["statusText"] == ""
    assert err_state["errorText"] == "无法读取剪贴板，请手动粘贴"
    assert err_state["errorRole"] == "alert"

    # 4. Missing navigator.clipboard (non-secure context) uses the same fallback
    page.evaluate(
        """() => {
            Object.defineProperty(navigator, "clipboard", {
                configurable: true,
                value: undefined,
            });
            document.getElementById("statusError").textContent = "";
        }"""
    )
    page.locator("#paste").focus()
    page.locator("#paste").click()
    page.wait_for_function("() => document.getElementById('statusError').textContent === '无法读取剪贴板，请手动粘贴'")
    assert page.evaluate("() => document.activeElement.id") == "url"


@pytest.mark.web_a11y
def test_url_placeholder_computed_contrast_meets_wcag_aa(page, live_server_url: str):
    from tests.a11y_helpers import _contrast_ratio

    page.route("**/api/health", lambda route: route.fulfill(json={"engines": []}))
    page.goto(live_server_url, wait_until="networkidle")

    styles = page.evaluate(
        """() => {
            const el = document.getElementById("url");
            const bg = getComputedStyle(el).backgroundColor;
            const ph = getComputedStyle(el, "::placeholder");
            return {
                bg,
                color: ph.color,
                opacity: ph.opacity,
            };
        }"""
    )
    assert styles["color"] == "rgb(147, 160, 184)"
    assert styles["opacity"] == "1"

    def parse_rgb(value: str) -> tuple[float, float, float]:
        match = re.match(r"rgba?\(\s*([\d.]+)\s*,\s*([\d.]+)\s*,\s*([\d.]+)", value)
        assert match, f"Unexpected CSS color: {value}"
        return (float(match.group(1)), float(match.group(2)), float(match.group(3)))

    ratio = _contrast_ratio(parse_rgb(styles["color"]), parse_rgb(styles["bg"]))
    assert ratio >= 7.0, f"Expected placeholder contrast >= 7.0:1, got {ratio:.2f}:1 ({styles})"


@pytest.mark.web_a11y
def test_image_gallery_download(page, live_server_url, monkeypatch):
    """Use the real FastAPI image endpoints; mock only the upstream post and files."""
    import httpx
    from playwright.sync_api import expect
    from app import network
    from tests.test_images import PNG, POST, use_transport

    def upstream(request):
        if str(request.url) == POST:
            return httpx.Response(200, html='<article><img src="/one"><img src="/two"></article>')
        return httpx.Response(200, content=PNG, headers={"Content-Type": "image/png"})

    monkeypatch.setattr(network, "resolve_allowed_ips", lambda *args, **kwargs: ["93.184.216.34"])
    use_transport(monkeypatch, upstream)
    page.route("**/api/health", lambda route: route.fulfill(json={"engines": []}))
    page.set_viewport_size({"width": 320, "height": 640})
    page.goto(live_server_url)
    page.locator("#url").fill(POST)
    page.locator("#parseImages").press("Enter")
    expect(page.locator("#galleryTitle")).to_be_focused()
    expect(page.locator("#imageView")).to_be_visible()
    expect(page.locator("#imageStatus")).to_contain_text("第 1 / 2 张")
    page.locator("#imageNext").press("Enter")
    expect(page.locator("#imageStatus")).to_contain_text("第 2 / 2 张 · PNG")
    assert not page.evaluate("document.documentElement.scrollWidth > innerWidth")
    with page.expect_download() as saved:
        page.locator("#imageSave").click()
    assert saved.value.suggested_filename == "image-02.png"
    assert saved.value.path().read_bytes() == PNG
    page.locator("#url").fill("")
    page.locator("#parse").click()
    expect(page.locator("#gallery")).to_be_hidden()


@pytest.mark.web_a11y
def test_gallery_reveals_before_image_status_and_cancels_stale_raf(
    page,
    live_server_url: str,
):
    from tests.a11y_helpers import get_live_region_attributes
    from tests.test_images import PNG

    page.route("**/api/health", lambda route: route.fulfill(json={"engines": []}))

    def handle_images(route):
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
                            {"index": 1, "download_url": "/api/images?job=img_raf_1&index=1"},
                            {"index": 2, "download_url": "/api/images?job=img_raf_1&index=2"},
                        ],
                    }
                ),
            )
            return
        route.fulfill(status=200, content_type="image/png", body=PNG)

    page.route("**/api/images*", handle_images)
    page.route(
        "**/api/parse",
        lambda route: route.fulfill(
            status=200,
            content_type="application/json",
            body=json.dumps(
                {
                    "ok": True,
                    "title": "切换到视频解析",
                    "ext": "mp4",
                    "filesize": 2048,
                    "extractor": "yt-dlp",
                    "platform": "demo",
                    "preview_available": False,
                    "job": "job_video_switch_1",
                }
            ),
        ),
    )

    page.goto(live_server_url, wait_until="networkidle")

    # 1. Record exact MutationObserver order of #gallery unhiding vs #imageStatus text mutating
    page.evaluate(
        """() => {
            window.__galleryEvents = [];
            const galleryEl = document.getElementById("gallery");
            const statusEl = document.getElementById("imageStatus");
            new MutationObserver(() => {
                if (!galleryEl.hidden) {
                    window.__galleryEvents.push({
                        kind: "gallery-visible",
                        statusText: statusEl.textContent,
                    });
                }
            }).observe(galleryEl, { attributes: true, attributeFilter: ["hidden"] });
            new MutationObserver(() => {
                const text = (statusEl.textContent || "").trim();
                if (text) {
                    window.__galleryEvents.push({
                        kind: "image-status-text",
                        galleryHidden: galleryEl.hidden,
                        statusText: text,
                    });
                }
            }).observe(statusEl, { childList: true, characterData: true, subtree: true });
        }"""
    )

    page.locator("#url").fill("https://example.com/post/gallery-order")
    page.locator("#parseImages").click()
    page.wait_for_function("() => document.getElementById('imageStatus').textContent.includes('PNG')")

    events = page.evaluate("() => window.__galleryEvents")
    kinds = [e["kind"] for e in events]
    assert "gallery-visible" in kinds and "image-status-text" in kinds, f"Unexpected events: {events}"
    assert kinds.index("gallery-visible") < kinds.index("image-status-text"), (
        f"#gallery must become visible before #imageStatus mutates: {events}"
    )
    reveal_event = next(e for e in events if e["kind"] == "gallery-visible")
    status_event = next(e for e in events if e["kind"] == "image-status-text")
    assert reveal_event["statusText"] == ""
    assert status_event["galleryHidden"] is False

    live_info = get_live_region_attributes(page, "#imageStatus")
    assert live_info["isLive"] is True
    assert live_info["role"] == "status"
    assert live_info["ariaLive"] == "polite"
    assert live_info["ariaAtomic"] == "true"

    # 2. Stale requestAnimationFrame from #gallery reveal must be cancelled when switching to video parse
    page.evaluate(
        """() => {
            window.__pendingRafs = [];
            window.__origRaf = window.requestAnimationFrame.bind(window);
            window.requestAnimationFrame = (cb) => {
                window.__pendingRafs.push(cb);
                return window.__pendingRafs.length;
            };
            window.__origFetch = window.fetch.bind(window);
            window.fetch = (url, opts) => {
                if (typeof url === "string" && url.startsWith("/api/images?")) {
                    return new Promise(() => {});
                }
                return window.__origFetch(url, opts);
            };
        }"""
    )

    page.locator("#url").fill("https://example.com/post/gallery-stale")
    page.locator("#parseImages").click()
    page.wait_for_selector("#gallery:not([hidden])")
    assert page.evaluate("() => window.__pendingRafs.length") >= 1
    assert page.locator("#imageStatus").text_content() == ""

    # Immediately switch to video parsing before flushing the queued rAF callback
    page.locator("#url").fill("https://example.com/video/switch")
    page.locator("#parse").click()
    page.wait_for_selector("#result:not([hidden])")

    page.evaluate(
        """() => {
            const cbs = window.__pendingRafs.splice(0);
            for (const cb of cbs) cb(performance.now());
            window.requestAnimationFrame = window.__origRaf;
            window.fetch = window.__origFetch;
        }"""
    )

    assert page.locator("#gallery").is_hidden()
    assert page.locator("#imageStatus").text_content() == ""


@pytest.mark.web_a11y
def test_gallery_error_alerts_inline_recovery_and_focus(
    page,
    live_server_url: str,
):
    from playwright.sync_api import expect
    from tests.a11y_helpers import get_live_region_attributes
    from tests.test_images import PNG

    page.route("**/api/health", lambda route: route.fulfill(json={"engines": []}))

    state = {"post_calls": 0, "get_mode": "502"}

    def handle_images(route):
        if route.request.method == "POST":
            state["post_calls"] += 1
            route.fulfill(
                status=200,
                content_type="application/json",
                body=json.dumps(
                    {
                        "ok": True,
                        "media_type": "image",
                        "source": "gallery",
                        "images": [
                            {
                                "index": 1,
                                "download_url": f"/api/images?job=img_err_{state['post_calls']}&index=1",
                            }
                        ],
                    }
                ),
            )
            return

        mode = state["get_mode"]
        if mode == "502":
            route.fulfill(
                status=502,
                content_type="application/json",
                body=json.dumps({"detail": "上游图片加载失败"}),
            )
        elif mode == "429":
            route.fulfill(
                status=429,
                content_type="application/json",
                body=json.dumps({"detail": "请求过于频繁，请稍后重试"}),
            )
        elif mode == "404":
            route.fulfill(
                status=404,
                content_type="application/json",
                body=json.dumps({"detail": "图片不存在或已过期，请重新提取"}),
            )
        elif mode == "non-json":
            route.fulfill(status=502, content_type="text/plain", body="Bad Gateway")
        elif mode == "bad-mime":
            route.fulfill(status=200, content_type="image/svg+xml", body="<svg/>")
        else:
            route.fulfill(status=200, content_type="image/png", body=PNG)

    page.route("**/api/images*", handle_images)
    page.goto(live_server_url, wait_until="networkidle")

    # 1. HTTP 502 shows assertive #imageError, clears #imageStatus, focuses #imageRetry; Enter retries and recovers
    page.locator("#url").fill("https://example.com/post/err")
    page.locator("#parseImages").click()
    page.wait_for_selector("#imageErrorActions:not([hidden])")

    live_err = get_live_region_attributes(page, "#imageError")
    assert live_err["isLive"] is True
    assert live_err["role"] == "alert"
    assert live_err["ariaLive"] == "assertive"
    assert live_err["ariaAtomic"] == "true"
    assert "上游图片加载失败" in live_err["text"]
    assert page.locator("#imageStatus").text_content() == ""
    expect(page.locator("#imageRetry")).to_be_focused()

    state["get_mode"] = "ok"
    page.keyboard.press("Enter")
    expect(page.locator("#imageView")).to_be_visible()
    expect(page.locator("#imageErrorActions")).to_be_hidden()
    assert page.locator("#imageError").text_content() == ""
    expect(page.locator("#imageStatus")).to_contain_text("第 1 / 1 张 · PNG")
    assert page.evaluate("() => document.getElementById('gallery').contains(document.activeElement)") is True

    # 2. HTTP 429 focuses #imageRetry
    state["get_mode"] = "429"
    page.locator("#parseImages").click()
    page.wait_for_selector("#imageErrorActions:not([hidden])")
    expect(page.locator("#imageError")).to_contain_text("请求过于频繁")
    expect(page.locator("#imageRetry")).to_be_focused()

    # 3. Non-JSON error body falls back cleanly without crashing
    state["get_mode"] = "non-json"
    page.keyboard.press("Enter")
    page.wait_for_function("() => document.getElementById('imageError').textContent.includes('上游图片加载失败')")
    expect(page.locator("#imageErrorActions")).to_be_visible()
    expect(page.locator("#imageRetry")).to_be_focused()

    # 4. Decode / unsupported format failure announces in #imageError and focuses #imageRetry
    state["get_mode"] = "bad-mime"
    page.keyboard.press("Enter")
    page.wait_for_function("() => document.getElementById('imageError').textContent.includes('图片无法显示')")
    expect(page.locator("#imageRetry")).to_be_focused()

    # 5. HTTP 404 focuses #imageReparse; pressing Enter re-extracts
    state["get_mode"] = "404"
    page.locator("#parseImages").click()
    page.wait_for_selector("#imageErrorActions:not([hidden])")
    expect(page.locator("#imageError")).to_contain_text("图片不存在或已过期")
    expect(page.locator("#imageReparse")).to_be_focused()

    posts_before = state["post_calls"]
    state["get_mode"] = "ok"
    page.keyboard.press("Enter")
    expect(page.locator("#imageView")).to_be_visible()
    assert state["post_calls"] == posts_before + 1

    # 6. Empty #url + #imageReparse focuses #url instead of posting
    state["get_mode"] = "404"
    page.locator("#parseImages").click()
    page.wait_for_selector("#imageErrorActions:not([hidden])")
    page.locator("#url").fill("")
    posts_before_empty = state["post_calls"]
    page.locator("#imageReparse").click()
    expect(page.locator("#url")).to_be_focused()
    assert state["post_calls"] == posts_before_empty

    # 7. Do not steal focus when user moved focus outside #gallery while image fails
    page.locator("#url").fill("https://example.com/post/no-steal")
    state["get_mode"] = "502"
    page.evaluate(
        """() => {
            window.__origFetch = window.fetch.bind(window);
            window.fetch = (url, opts) => {
                if (typeof url === "string" && url.startsWith("/api/images?")) {
                    return new Promise((resolve) => {
                        window.__resolveImgErr = () => resolve(
                            new Response(JSON.stringify({ detail: "延迟失败" }), {
                                status: 502,
                                headers: { "Content-Type": "application/json" },
                            })
                        );
                    });
                }
                return window.__origFetch(url, opts);
            };
        }"""
    )
    page.locator("#parseImages").click()
    page.wait_for_function("() => typeof window.__resolveImgErr === 'function'")
    page.locator("#url").focus()
    expect(page.locator("#url")).to_be_focused()
    page.evaluate("() => { window.__resolveImgErr(); window.fetch = window.__origFetch; }")
    page.wait_for_selector("#imageErrorActions:not([hidden])")
    expect(page.locator("#imageError")).to_contain_text("延迟失败")
    expect(page.locator("#url")).to_be_focused()


@pytest.mark.web_a11y
def test_audio_preview_error_relocates_focus_without_stealing_elsewhere(page, live_server_url: str):
    page.route("**/api/health", lambda route: route.fulfill(json={"engines": []}))
    page.route(
        "**/api/preview*",
        lambda route: route.fulfill(path=ROOT / "tests" / "fixtures" / "sample.webm", content_type="video/webm"),
    )

    parse_seq = {"n": 0}

    def fulfill_audio(route):
        parse_seq["n"] += 1
        job = f"job_audio_preview_err_{parse_seq['n']}"
        route.fulfill(
            status=200,
            content_type="application/json",
            body=json.dumps(
                {
                    "ok": True,
                    "title": f"音频预览出错 {parse_seq['n']}",
                    "ext": "m4a",
                    "filesize": 512000,
                    "extractor": "fixture",
                    "platform": "demo",
                    "audio_only": True,
                    "direct_url": "https://cdn.example.invalid/audio.m4a",
                    "preview_url": f"/api/preview?job={job}",
                    "job": job,
                }
            ),
        )

    page.route("**/api/audio", fulfill_audio)
    page.goto(live_server_url, wait_until="networkidle")

    def run_audio_parse(idx: int) -> None:
        page.locator("#url").fill(f"https://example.com/audio/9000{idx}")
        page.locator("#parseAudio").click()
        page.wait_for_function(
            "expected => document.getElementById('audioTitle').textContent === expected && !document.getElementById('audioPreview').hidden",
            arg=f"音频预览出错 {idx}",
        )

    # 1. Focus on #audioPreview moves to #audioDl when audio preview errors
    run_audio_parse(1)
    page.locator("#audioPreview").focus()
    assert page.evaluate("() => document.activeElement.id") == "audioPreview"
    page.evaluate("() => document.getElementById('audioPreview').dispatchEvent(new Event('error'))")
    after_err = page.evaluate(
        """() => ({
            activeId: document.activeElement.id,
            previewHidden: document.getElementById("audioPreview").hidden,
            hintText: document.getElementById("audioPreviewHint").textContent,
        })"""
    )
    assert after_err["activeId"] == "audioDl"
    assert after_err["previewHidden"] is True
    assert "无法在线预览" in after_err["hintText"]

    # 2. Fallback to #audioTitle when #audioDl is hidden
    run_audio_parse(2)
    page.evaluate("() => { document.getElementById('audioDl').hidden = true; }")
    page.locator("#audioPreview").focus()
    page.evaluate("() => document.getElementById('audioPreview').dispatchEvent(new Event('error'))")
    assert page.evaluate("() => document.activeElement.id") == "audioTitle"
    page.evaluate("() => { document.getElementById('audioDl').hidden = false; }")

    # 3. Do not steal focus when activeElement is outside #audioPreview
    run_audio_parse(3)
    page.locator("#url").focus()
    assert page.evaluate("() => document.activeElement.id") == "url"
    page.evaluate("() => document.getElementById('audioPreview').dispatchEvent(new Event('error'))")
    assert page.evaluate("() => document.activeElement.id") == "url"

    # 4. Do not relocate focus when #audioResult is already hidden
    run_audio_parse(4)
    page.locator("#audioPreview").focus()
    page.evaluate(
        """() => {
            document.getElementById("audioResult").hidden = true;
            document.getElementById("audioPreview").dispatchEvent(new Event("error"));
        }"""
    )
    assert page.evaluate("() => document.activeElement.id") not in {"audioDl", "audioTitle"}


@pytest.mark.web_a11y
def test_audio_download_error_inline_recovery_and_focus(page, live_server_url: str):
    from playwright.sync_api import expect
    from tests.a11y_helpers import get_live_region_attributes

    page.route("**/api/health", lambda route: route.fulfill(json={"engines": []}))

    state = {"audio_posts": 0, "prepare_mode": "502"}

    def handle_audio(route):
        state["audio_posts"] += 1
        job = f"audio_err_job_{state['audio_posts']}"
        route.fulfill(
            status=200,
            content_type="application/json",
            body=json.dumps(
                {
                    "ok": True,
                    "title": f"音频下载恢复 {state['audio_posts']}",
                    "ext": "m4a",
                    "filesize": 102400,
                    "extractor": "fixture",
                    "platform": "demo",
                    "audio_only": True,
                    "direct_url": "https://cdn.example.invalid/audio.m4a",
                    "job": job,
                }
            ),
        )

    def handle_prepare(route):
        mode = state["prepare_mode"]
        if mode == "502":
            route.fulfill(
                status=502,
                content_type="application/json",
                body=json.dumps({"detail": "上游音频下载失败"}),
            )
        elif mode == "404":
            route.fulfill(
                status=404,
                content_type="application/json",
                body=json.dumps({"detail": "音频任务不存在或已过期，请重新提取"}),
            )
        else:
            job = f"audio_err_job_{state['audio_posts']}"
            route.fulfill(
                status=200,
                content_type="application/json",
                body=json.dumps(
                    {
                        "ok": True,
                        "download_url": f"/api/audio/download?job={job}",
                        "filename": "recovered.m4a",
                        "filesize": 102400,
                    }
                ),
            )

    page.route("**/api/audio", handle_audio)
    page.route("**/api/audio/download/prepare", handle_prepare)
    page.route(
        "**/api/audio/download?*",
        lambda route: route.fulfill(
            status=200,
            headers={
                "Content-Disposition": 'attachment; filename="recovered.m4a"',
                "Content-Type": "audio/mp4",
            },
            body=b"\x00\x00\x00\x18ftypM4A ",
        ),
    )

    page.goto(live_server_url, wait_until="networkidle")
    page.locator("#url").fill("https://example.com/audio/err")
    page.locator("#parseAudio").click()
    page.wait_for_selector("#audioResult:not([hidden])")

    # 1. HTTP 502 shows assertive #audioDlError, reveals #audioDlErrorActions, focuses #audioDlRetry
    page.locator("#audioDl").focus()
    page.keyboard.press("Enter")
    page.wait_for_selector("#audioDlErrorActions:not([hidden])")

    live_err = get_live_region_attributes(page, "#audioDlError")
    assert live_err["isLive"] is True
    assert live_err["role"] == "alert"
    assert "上游音频下载失败" in live_err["text"]
    assert page.locator("#audioDlStatus").text_content() == ""
    expect(page.locator("#audioDlRetry")).to_be_focused()

    # Pressing Enter on #audioDlRetry retries, returns focus to #audioDl, and succeeds
    state["prepare_mode"] = "ok"
    with page.expect_download(timeout=5000) as dl_info:
        page.keyboard.press("Enter")
    assert dl_info.value.suggested_filename == "recovered.m4a"
    expect(page.locator("#audioDlErrorActions")).to_be_hidden()
    assert page.locator("#audioDlError").text_content() == ""
    expect(page.locator("#audioDlStatus")).to_contain_text("已开始下载")
    expect(page.locator("#audioDl")).to_be_focused()

    # 2. HTTP 404 focuses #audioDlReparse; pressing Enter re-extracts audio
    state["prepare_mode"] = "404"
    page.locator("#audioDl").focus()
    page.keyboard.press("Enter")
    page.wait_for_selector("#audioDlErrorActions:not([hidden])")
    expect(page.locator("#audioDlError")).to_contain_text("重新提取")
    expect(page.locator("#audioDlReparse")).to_be_focused()

    posts_before = state["audio_posts"]
    page.keyboard.press("Enter")
    page.wait_for_function("expected => document.getElementById('audioTitle').textContent === expected", arg=f"音频下载恢复 {posts_before + 1}")
    assert state["audio_posts"] == posts_before + 1
    expect(page.locator("#audioTitle")).to_be_focused()

    # 3. Empty #url + #audioDlReparse focuses #url instead of posting
    page.locator("#audioDl").focus()
    page.keyboard.press("Enter")
    page.wait_for_selector("#audioDlErrorActions:not([hidden])")
    page.locator("#url").fill("")
    posts_before_empty = state["audio_posts"]
    page.locator("#audioDlReparse").click()
    expect(page.locator("#url")).to_be_focused()
    assert state["audio_posts"] == posts_before_empty

