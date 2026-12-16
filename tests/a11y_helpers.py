"""Shared Playwright, axe-core, keyboard focus, and report helpers for Web a11y gates."""

from __future__ import annotations

from dataclasses import asdict, dataclass, field
from datetime import datetime, timezone
import html
import json
import os
from pathlib import Path
from typing import TYPE_CHECKING, Any

if TYPE_CHECKING:
    from playwright.sync_api import Page

WCAG_22_TAGS: list[str] = [
    "wcag2a",
    "wcag2aa",
    "wcag21a",
    "wcag21aa",
    "wcag22aa",
    "best-practice",
]

BASELINE_AXE_ALLOWLIST: dict[str, set[str]] = {}


@dataclass
class AxeViolationNode:
    rule_id: str
    impact: str
    help_text: str
    help_url: str
    target: list[str]
    failure_summary: str
    allowlisted: bool = False


@dataclass
class AxeStateReport:
    state: str
    url: str
    tags: list[str]
    violation_count: int
    unexpected_violation_count: int
    pass_count: int
    incomplete_count: int
    violations: list[AxeViolationNode] = field(default_factory=list)


@dataclass
class FlowCheckResult:
    flow_id: str
    step: str
    wcag_criteria: list[str]
    status: str  # "passed" | "failed" | "expected_failure"
    details: str


class WebA11yReportCollector:
    """Collects axe-core and keyboard flow results and writes JSON + HTML artifacts."""

    def __init__(self, output_dir: str | Path | None = None) -> None:
        raw_dir = output_dir or os.environ.get("WEB_A11Y_REPORT_DIR", "artifacts/web-a11y")
        self.output_dir = Path(raw_dir)
        self.generated_at = datetime.now(timezone.utc).isoformat()
        self.axe_scans: list[AxeStateReport] = []
        self.flow_checks: list[FlowCheckResult] = []

    def add_axe_scan(self, scan: AxeStateReport) -> None:
        self.axe_scans.append(scan)

    def add_flow_check(self, check: FlowCheckResult) -> None:
        self.flow_checks.append(check)

    def to_dict(self) -> dict[str, Any]:
        unexpected_axe = sum(s.unexpected_violation_count for s in self.axe_scans)
        total_axe = sum(s.violation_count for s in self.axe_scans)
        failed_flows = sum(1 for f in self.flow_checks if f.status == "failed")
        expected_failures = sum(1 for f in self.flow_checks if f.status == "expected_failure")
        passed_flows = sum(1 for f in self.flow_checks if f.status == "passed")
        return {
            "surface": "web",
            "generated_at": self.generated_at,
            "wcag_tags": WCAG_22_TAGS,
            "summary": {
                "states_scanned": len(self.axe_scans),
                "total_axe_violation_nodes": total_axe,
                "unexpected_axe_violation_nodes": unexpected_axe,
                "flow_checks_total": len(self.flow_checks),
                "flow_checks_passed": passed_flows,
                "flow_checks_expected_failure": expected_failures,
                "flow_checks_failed": failed_flows,
                "gate_passed": unexpected_axe == 0 and failed_flows == 0 and expected_failures == 0,
            },
            "axe_scans": [asdict(s) for s in self.axe_scans],
            "flow_checks": [asdict(f) for f in self.flow_checks],
        }

    def write_reports(self) -> tuple[Path, Path]:
        self.output_dir.mkdir(parents=True, exist_ok=True)
        payload = self.to_dict()
        json_path = self.output_dir / "web_a11y_report.json"
        html_path = self.output_dir / "web_a11y_report.html"
        json_path.write_text(json.dumps(payload, indent=2, ensure_ascii=False), encoding="utf-8")
        html_path.write_text(self._render_html(payload), encoding="utf-8")
        return json_path, html_path

    def _render_html(self, payload: dict[str, Any]) -> str:
        summary = payload["summary"]
        axe_rows: list[str] = []
        for scan in payload["axe_scans"]:
            if not scan["violations"]:
                axe_rows.append(
                    f"<tr><td>{html.escape(scan['state'])}</td>"
                    f"<td>-</td><td>pass</td><td>0 violations</td><td>-</td></tr>"
                )
            for node in scan["violations"]:
                status = "allowlisted (baseline)" if node["allowlisted"] else "REGRESSION"
                badge_cls = "warn" if node["allowlisted"] else "fail"
                axe_rows.append(
                    f"<tr>"
                    f"<td>{html.escape(scan['state'])}</td>"
                    f"<td><code>{html.escape(node['rule_id'])}</code></td>"
                    f"<td class='{badge_cls}'>{html.escape(status)}</td>"
                    f"<td><code>{html.escape(', '.join(node['target']))}</code></td>"
                    f"<td>{html.escape(node['failure_summary'])}</td>"
                    f"</tr>"
                )

        flow_rows: list[str] = []
        for check in payload["flow_checks"]:
            cls = {"passed": "pass", "expected_failure": "warn"}.get(check["status"], "fail")
            flow_rows.append(
                f"<tr>"
                f"<td><code>{html.escape(check['flow_id'])}</code></td>"
                f"<td>{html.escape(check['step'])}</td>"
                f"<td>{html.escape(', '.join(check['wcag_criteria']))}</td>"
                f"<td class='{cls}'>{html.escape(check['status'])}</td>"
                f"<td>{html.escape(check['details'])}</td>"
                f"</tr>"
            )

        return f"""<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <title>Web Accessibility Audit Report</title>
  <style>
    body {{ font-family: system-ui, sans-serif; margin: 24px; background: #0f172a; color: #e2e8f0; }}
    h1, h2 {{ color: #f8fafc; }}
    table {{ width: 100%; border-collapse: collapse; margin: 16px 0 28px; }}
    th, td {{ border: 1px solid #334155; padding: 8px 10px; text-align: left; vertical-align: top; }}
    th {{ background: #1e293b; }}
    code {{ color: #93c5fd; }}
    .pass {{ color: #34d399; font-weight: 600; }}
    .warn {{ color: #fbbf24; font-weight: 600; }}
    .fail {{ color: #f87171; font-weight: 700; }}
    .meta {{ color: #94a3b8; font-size: 13px; }}
  </style>
</head>
<body>
  <h1>Web Accessibility Audit Report (Playwright + axe-core)</h1>
  <p class="meta">Generated: {html.escape(payload['generated_at'])} | Tags: {html.escape(', '.join(payload['wcag_tags']))}</p>
  <p>
    States scanned: <strong>{summary['states_scanned']}</strong> |
    Total axe nodes: <strong>{summary['total_axe_violation_nodes']}</strong> |
    Unexpected axe regressions: <strong>{summary['unexpected_axe_violation_nodes']}</strong> |
    Flow checks: <strong>{summary['flow_checks_passed']} passed / {summary['flow_checks_expected_failure']} baseline xfail / {summary['flow_checks_failed']} failed</strong>
  </p>
  <h2>axe-core WCAG 2.2 A/AA Scans</h2>
  <table>
    <thead><tr><th>State</th><th>Rule</th><th>Status</th><th>Target</th><th>Details</th></tr></thead>
    <tbody>{''.join(axe_rows)}</tbody>
  </table>
  <h2>Keyboard-Only Fixture Flows</h2>
  <table>
    <thead><tr><th>Flow</th><th>Step</th><th>WCAG 2.2</th><th>Status</th><th>Details</th></tr></thead>
    <tbody>{''.join(flow_rows)}</tbody>
  </table>
</body>
</html>
"""


def _is_allowlisted(rule_id: str, targets: list[str], allowlist: dict[str, set[str]]) -> bool:
    allowed_targets = allowlist.get(rule_id)
    if not allowed_targets:
        return False
    return any(t in allowed_targets for t in targets)


def run_axe_scan(
    page: Page,
    state_name: str,
    *,
    tags: list[str] | None = None,
    allowlist: dict[str, set[str]] | None = None,
    collector: WebA11yReportCollector | None = None,
) -> AxeStateReport:
    """Run axe-core against the current page state and classify violations."""
    from axe_playwright_python.sync_playwright import Axe

    active_tags = list(tags or WCAG_22_TAGS)
    active_allowlist = BASELINE_AXE_ALLOWLIST if allowlist is None else allowlist
    raw = Axe().run(
        page,
        options={"runOnly": {"type": "tag", "values": active_tags}},
    ).response

    nodes: list[AxeViolationNode] = []
    unexpected = 0
    for violation in raw.get("violations", []):
        rule_id = violation.get("id", "unknown")
        impact = violation.get("impact") or "unknown"
        help_text = violation.get("help") or ""
        help_url = violation.get("helpUrl") or ""
        for node in violation.get("nodes", []):
            targets = [str(t) for t in node.get("target", [])]
            summary = node.get("failureSummary") or ""
            is_allowed = _is_allowlisted(rule_id, targets, active_allowlist)
            if not is_allowed:
                unexpected += 1
            nodes.append(
                AxeViolationNode(
                    rule_id=rule_id,
                    impact=impact,
                    help_text=help_text,
                    help_url=help_url,
                    target=targets,
                    failure_summary=summary,
                    allowlisted=is_allowed,
                )
            )

    report = AxeStateReport(
        state=state_name,
        url=page.url,
        tags=active_tags,
        violation_count=len(nodes),
        unexpected_violation_count=unexpected,
        pass_count=len(raw.get("passes", [])),
        incomplete_count=len(raw.get("incomplete", [])),
        violations=nodes,
    )
    if collector is not None:
        collector.add_axe_scan(report)
    return report


def assert_no_unexpected_axe_violations(report: AxeStateReport) -> None:
    """Fail with an actionable WCAG message if any non-allowlisted axe violation exists."""
    unexpected = [v for v in report.violations if not v.allowlisted]
    if not unexpected:
        return
    lines = [f"Unexpected axe-core violations in state '{report.state}':"]
    for v in unexpected:
        lines.append(f"  - [{v.impact}] {v.rule_id} on {v.target}: {v.help_text} ({v.help_url})")
    raise AssertionError("\n".join(lines))


def get_active_element_info(page: Page) -> dict[str, Any]:
    """Inspect document.activeElement tag, id, role, accessible name, and focus ring."""
    return page.evaluate(
        """() => {
            const el = document.activeElement;
            if (!el) return { tag: null, id: "", role: "", name: "", hasVisibleFocus: false };
            const style = window.getComputedStyle(el);
            const outlineWidth = parseFloat(style.outlineWidth || "0") || 0;
            const outlineVisible = style.outlineStyle !== "none" && outlineWidth > 0;
            const boxShadowVisible = style.boxShadow && style.boxShadow !== "none";
            const ariaLabel = el.getAttribute("aria-label") || "";
            const title = el.getAttribute("title") || "";
            const text = (el.innerText || el.textContent || "").trim();
            return {
                tag: el.tagName,
                id: el.id || "",
                role: el.getAttribute("role") || "",
                name: (ariaLabel || title || text).trim(),
                outlineStyle: style.outlineStyle,
                outlineWidth: style.outlineWidth,
                boxShadow: style.boxShadow,
                hasVisibleFocus: outlineVisible || boxShadowVisible,
            };
        }"""
    )


def tab_until_selector(
    page: Page,
    selector: str,
    *,
    max_tabs: int = 30,
    within_selector: str | None = None,
) -> tuple[bool, list[str]]:
    """Press Tab up to max_tabs times until document.activeElement matches selector.

    When within_selector is provided, immediately stops and returns (False, visited)
    if focus hits BODY or leaves within_selector.
    """
    visited: list[str] = []
    for _ in range(max_tabs):
        page.keyboard.press("Tab")
        info = page.evaluate(
            """([sel, containerSel]) => {
                const el = document.activeElement;
                if (!el) return { matched: false, inContainer: false, desc: "null" };
                const desc = el.tagName + (el.id ? "#" + el.id : "");
                const inContainer = !containerSel
                    || (el !== document.body && Boolean(el.closest(containerSel)));
                return { matched: el.matches(sel), inContainer, desc };
            }""",
            [selector, within_selector],
        )
        visited.append(info["desc"])
        if not info["inContainer"]:
            return False, visited
        if info["matched"]:
            return True, visited
    return False, visited


def get_live_region_attributes(page: Page, selector: str) -> dict[str, Any]:
    """Return ARIA live-region semantics for selector."""
    return page.evaluate(
        """(sel) => {
            const el = document.querySelector(sel);
            if (!el) return { exists: false };
            const role = el.getAttribute("role") || "";
            const ariaLive = el.getAttribute("aria-live") || "";
            const ariaAtomic = el.getAttribute("aria-atomic") || "";
            const style = getComputedStyle(el);
            const hidden = Boolean(el.closest("[hidden], [aria-hidden='true']")) ||
                style.display === "none" || style.visibility === "hidden";
            const isLive = !hidden && (Boolean(ariaLive && ariaLive !== "off") || role === "status" || role === "alert");
            return {
                exists: true,
                hidden,
                role,
                ariaLive,
                ariaAtomic,
                isLive,
                text: (el.textContent || "").trim(),
            };
        }""",
        selector,
    )


def get_accessible_name(page: Page, selector: str) -> str:
    """Compute an element's explicit accessible name (aria-label / aria-labelledby / title)."""
    return page.evaluate(
        """(sel) => {
            const el = document.querySelector(sel);
            if (!el) return "";
            const ariaLabel = (el.getAttribute("aria-label") || "").trim();
            if (ariaLabel) return ariaLabel;
            const labelledBy = (el.getAttribute("aria-labelledby") || "").trim();
            if (labelledBy) {
                const parts = labelledBy.split(/\\s+/)
                    .map((id) => document.getElementById(id))
                    .filter(Boolean)
                    .map((n) => (n.textContent || "").trim())
                    .filter(Boolean);
                if (parts.length) return parts.join(" ");
            }
            const title = (el.getAttribute("title") || "").trim();
            if (title) return title;
            return "";
        }""",
        selector,
    )


def _srgb_channel_to_linear(channel: float) -> float:
    c = max(0.0, min(255.0, channel)) / 255.0
    if c <= 0.04045:
        return c / 12.92
    return ((c + 0.055) / 1.055) ** 2.4


def _relative_luminance(rgb: tuple[float, float, float]) -> float:
    r, g, b = rgb
    return (
        0.2126 * _srgb_channel_to_linear(r)
        + 0.7152 * _srgb_channel_to_linear(g)
        + 0.0722 * _srgb_channel_to_linear(b)
    )


def _contrast_ratio(
    fg: tuple[float, float, float],
    bg: tuple[float, float, float],
) -> float:
    l1 = _relative_luminance(fg)
    l2 = _relative_luminance(bg)
    lighter, darker = (l1, l2) if l1 >= l2 else (l2, l1)
    return (lighter + 0.05) / (darker + 0.05)


def _composite_rgba(
    fg: tuple[float, float, float, float],
    bg: tuple[float, float, float],
) -> tuple[float, float, float]:
    r, g, b, a = fg
    alpha = max(0.0, min(1.0, a))
    return (
        r * alpha + bg[0] * (1.0 - alpha),
        g * alpha + bg[1] * (1.0 - alpha),
        b * alpha + bg[2] * (1.0 - alpha),
    )


def measure_control_border_contrast(
    page: Page,
    selectors: list[str],
) -> list[dict[str, Any]]:
    """Measure WCAG 1.4.11 computed border contrast for visible, enabled controls.

    Hidden elements (including those inside closed <details>) and disabled controls
    (disabled or aria-disabled="true") are returned with skipped=True.
    Translucent ancestor backgrounds (such as --card over --bg) are composited
    bottom-up so results stay consistent across Chromium and Firefox.
    """
    raw_items: list[dict[str, Any]] = page.evaluate(
        """(sels) => {
            function parseColor(value) {
                if (!value || value === "transparent") return [0, 0, 0, 0];
                const m = value.match(/rgba?\\(\\s*([\\d.]+)[,\\s]+([\\d.]+)[,\\s]+([\\d.]+)(?:\\s*[,/]\\s*([\\d.]+%?))?\\s*\\)/i);
                if (!m) return null;
                let a = 1.0;
                if (m[4] !== undefined) {
                    a = m[4].endsWith("%") ? parseFloat(m[4]) / 100.0 : parseFloat(m[4]);
                }
                return [parseFloat(m[1]), parseFloat(m[2]), parseFloat(m[3]), a];
            }

            const bodyBg = parseColor(getComputedStyle(document.body).backgroundColor) || [11, 13, 18, 1];
            const htmlBg = parseColor(getComputedStyle(document.documentElement).backgroundColor) || [0, 0, 0, 0];

            return sels.map((sel) => {
                const el = document.querySelector(sel);
                if (!el) {
                    return { selector: sel, skipped: true, reason: "missing" };
                }
                const style = getComputedStyle(el);
                const rect = el.getBoundingClientRect();
                const inClosedDetails = Boolean(el.closest("details:not([open])")) && !el.closest("summary");
                const hidden = Boolean(el.closest("[hidden], [aria-hidden='true']")) ||
                    inClosedDetails ||
                    style.display === "none" ||
                    style.visibility === "hidden" ||
                    parseFloat(style.opacity || "1") === 0 ||
                    rect.width <= 0 ||
                    rect.height <= 0;
                if (hidden) {
                    return { selector: sel, skipped: true, reason: "hidden" };
                }
                const disabled = Boolean(el.disabled) || el.getAttribute("aria-disabled") === "true";
                if (disabled) {
                    return { selector: sel, skipped: true, reason: "disabled" };
                }

                const ancestorLayers = [];
                let cur = el.parentElement;
                while (cur && cur !== document.documentElement) {
                    const bg = parseColor(getComputedStyle(cur).backgroundColor);
                    if (bg && bg[3] > 0) {
                        ancestorLayers.push(bg);
                    }
                    cur = cur.parentElement;
                }
                if (htmlBg[3] > 0) {
                    ancestorLayers.push(htmlBg);
                }

                const borderWidth = parseFloat(style.borderTopWidth || "0") || 0;
                const borderStyle = style.borderTopStyle || "none";
                const borderColor = parseColor(style.borderTopColor);
                const ownBg = parseColor(style.backgroundColor);

                return {
                    selector: sel,
                    skipped: false,
                    reason: null,
                    borderWidth,
                    borderStyle,
                    borderColor,
                    ownBg,
                    bodyBg,
                    ancestorLayers,
                };
            });
        }""",
        selectors,
    )

    results: list[dict[str, Any]] = []
    for item in raw_items:
        if item["skipped"]:
            results.append(item)
            continue

        base_bg = (
            float(item["bodyBg"][0]),
            float(item["bodyBg"][1]),
            float(item["bodyBg"][2]),
        )
        # Composite ancestor layers from outermost to innermost
        outer_bg = base_bg
        for layer in reversed(item["ancestorLayers"]):
            outer_bg = _composite_rgba(
                (float(layer[0]), float(layer[1]), float(layer[2]), float(layer[3])),
                outer_bg,
            )

        own_bg_raw = item["ownBg"] or [0, 0, 0, 0]
        inner_bg = _composite_rgba(
            (float(own_bg_raw[0]), float(own_bg_raw[1]), float(own_bg_raw[2]), float(own_bg_raw[3])),
            outer_bg,
        )

        border_raw = item["borderColor"]
        if border_raw is None or item["borderWidth"] <= 0 or item["borderStyle"] == "none":
            results.append(
                {
                    "selector": item["selector"],
                    "skipped": False,
                    "reason": "no_border",
                    "contrast_ratio": 0.0,
                    "outer_contrast": 0.0,
                    "inner_contrast": 0.0,
                }
            )
            continue

        border_rgb = _composite_rgba(
            (float(border_raw[0]), float(border_raw[1]), float(border_raw[2]), float(border_raw[3])),
            outer_bg,
        )
        outer_contrast = _contrast_ratio(border_rgb, outer_bg)
        inner_contrast = _contrast_ratio(border_rgb, inner_bg)
        results.append(
            {
                "selector": item["selector"],
                "skipped": False,
                "reason": None,
                "contrast_ratio": min(outer_contrast, inner_contrast),
                "outer_contrast": outer_contrast,
                "inner_contrast": inner_contrast,
                "border_rgb": tuple(round(c, 1) for c in border_rgb),
                "outer_bg": tuple(round(c, 1) for c in outer_bg),
                "inner_bg": tuple(round(c, 1) for c in inner_bg),
            }
        )
    return results


def assert_control_border_contrast(
    page: Page,
    selectors: list[str],
    *,
    min_ratio: float = 3.0,
) -> list[dict[str, Any]]:
    """Assert that all visible, enabled controls meet the WCAG 1.4.11 border contrast minimum."""
    measurements = measure_control_border_contrast(page, selectors)
    failures: list[str] = []
    for m in measurements:
        if m["skipped"]:
            continue
        if m["contrast_ratio"] < min_ratio:
            failures.append(
                f"  - {m['selector']}: {m['contrast_ratio']:.2f}:1 < {min_ratio:.1f}:1 "
                f"(outer={m['outer_contrast']:.2f}:1, inner={m['inner_contrast']:.2f}:1)"
            )
    if failures:
        raise AssertionError(
            "Control border contrast below WCAG 1.4.11 minimum:\n" + "\n".join(failures)
        )
    return measurements


def measure_reflow_bounds(
    page: Page,
    selectors: list[str] | None = None,
) -> dict[str, Any]:
    """Measure viewport scroll width and bounding boxes of visible containers for WCAG 1.4.10 Reflow."""
    target_selectors = list(selectors or [])
    return page.evaluate(
        """(sels) => {
            const innerWidth = window.innerWidth;
            const docEl = document.documentElement;
            const containers = sels.map((sel) => {
                const el = document.querySelector(sel);
                if (!el) {
                    return { selector: sel, skipped: true, reason: "missing" };
                }
                const style = getComputedStyle(el);
                const rect = el.getBoundingClientRect();
                const hidden = Boolean(el.closest("[hidden], [aria-hidden='true']")) ||
                    style.display === "none" ||
                    style.visibility === "hidden" ||
                    rect.width <= 0 ||
                    rect.height <= 0;
                if (hidden) {
                    return { selector: sel, skipped: true, reason: "hidden" };
                }
                return {
                    selector: sel,
                    skipped: false,
                    reason: null,
                    left: rect.left,
                    right: rect.right,
                    width: rect.width,
                    scrollWidth: el.scrollWidth,
                    clientWidth: el.clientWidth,
                    overflowX: style.overflowX,
                    textOverflow: style.textOverflow,
                };
            });
            return {
                innerWidth,
                docScrollWidth: docEl.scrollWidth,
                docClientWidth: docEl.clientWidth,
                bodyScrollWidth: document.body.scrollWidth,
                containers,
            };
        }""",
        target_selectors,
    )


def assert_no_horizontal_overflow(
    page: Page,
    selectors: list[str] | None = None,
    *,
    tolerance_px: float = 1.0,
) -> dict[str, Any]:
    """Assert WCAG 1.4.10 reflow: no document horizontal overflow and containers stay within viewport."""
    metrics = measure_reflow_bounds(page, selectors)
    failures: list[str] = []
    inner_width = metrics["innerWidth"]
    doc_scroll_width = metrics["docScrollWidth"]
    if doc_scroll_width > inner_width:
        failures.append(
            f"  - documentElement.scrollWidth ({doc_scroll_width}px) > window.innerWidth ({inner_width}px)"
        )
    for item in metrics["containers"]:
        if item["skipped"]:
            continue
        sel = item["selector"]
        if item["left"] < -tolerance_px or item["right"] > inner_width + tolerance_px:
            failures.append(
                f"  - {sel} bounds [{item['left']:.1f}, {item['right']:.1f}] exceed viewport [0, {inner_width}]"
            )
        if item["scrollWidth"] > item["clientWidth"] + tolerance_px:
            failures.append(
                f"  - {sel} scrollWidth ({item['scrollWidth']}px) > clientWidth ({item['clientWidth']}px)"
            )
    if failures:
        raise AssertionError(
            "Horizontal overflow detected (WCAG 1.4.10 Reflow):\n" + "\n".join(failures)
        )
    return metrics


