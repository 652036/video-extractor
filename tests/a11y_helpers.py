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
