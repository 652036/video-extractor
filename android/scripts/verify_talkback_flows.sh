#!/usr/bin/env bash
set -euo pipefail

# Verifies Android TalkBack accessibility hierarchies across all three flows
# using offline debug fixture states on an attached Android emulator or device (API 34 recommended).

APP_ID="com.videoextractor.app"
MAIN_ACTIVITY="${APP_ID}/.MainActivity"
FIXTURE_ACTION="${APP_ID}.debug.A11Y_FIXTURE"
REPORT_DIR="${TALKBACK_REPORT_DIR:-android/app/build/reports/a11y}"
APK_PATH="${ANDROID_DEBUG_APK:-android/app/build/outputs/apk/debug/app-debug.apk}"
MAX_ATTEMPTS="${TALKBACK_MAX_ATTEMPTS:-2}"

mkdir -p "${REPORT_DIR}"
JSON_REPORT="${REPORT_DIR}/talkback_flows_report.json"
HTML_REPORT="${REPORT_DIR}/talkback_flows_report.html"
DUMP_DIR="${REPORT_DIR}/dumps"
mkdir -p "${DUMP_DIR}"

if ! command -v adb >/dev/null 2>&1; then
  echo "ERROR: adb is not installed or not in PATH" >&2
  exit 1
fi

echo "==> Waiting for Android device/emulator..."
timeout 30s adb wait-for-device

if [ -f "${APK_PATH}" ]; then
  echo "==> Installing debug APK: ${APK_PATH}"
  adb install -r "${APK_PATH}"
fi

# Grant notification permission on API 33+ so foreground download notifications can be inspected.
adb shell pm grant "${APP_ID}" android.permission.POST_NOTIFICATIONS 2>/dev/null || true

# Report whether TalkBack is present without changing the device's accessibility settings.
TALKBACK_INSTALLED="false"
packages=$(adb shell pm list packages)
if grep -Fxq "package:com.google.android.marvin.talkback" <<< "${packages}"; then
  TALKBACK_INSTALLED="true"
fi

cleanup() {
  # Pull any ATF JSON report produced by connectedDebugAndroidTest
  adb pull "/sdcard/Android/data/${APP_ID}/files/a11y/android_atf_report.json" "${REPORT_DIR}/android_atf_report.json" 2>/dev/null || true
  adb shell rm -f /sdcard/window_dump.xml 2>/dev/null || true
}
trap cleanup EXIT

dump_hierarchy() {
  local target_file="$1"
  local attempt=1
  while [ "${attempt}" -le "${MAX_ATTEMPTS}" ]; do
    if timeout 15s adb shell uiautomator dump /sdcard/window_dump.xml >/dev/null 2>&1 && \
       adb pull /sdcard/window_dump.xml "${target_file}" >/dev/null 2>&1; then
      return 0
    fi
    attempt=$((attempt + 1))
    sleep 2
  done
  return 1
}

launch_fixture_state() {
  local state_name="$1"
  local dump_file="$2"
  echo "==> Capturing fixture state: ${state_name}..."
  adb shell am start -W -n "${MAIN_ACTIVITY}" -a "${FIXTURE_ACTION}" --es state "${state_name}" >/dev/null
  sleep 2
  dump_hierarchy "${dump_file}"
}

echo "==> Launching ${MAIN_ACTIVITY} (Flow 1 initial)..."
adb shell am force-stop "${APP_ID}" || true
adb shell am start -W -n "${MAIN_ACTIVITY}" >/dev/null
sleep 2
dump_hierarchy "${DUMP_DIR}/flow1_initial.xml"

launch_fixture_state "flow1_error" "${DUMP_DIR}/flow1_error.xml"
launch_fixture_state "flow2_preview" "${DUMP_DIR}/flow2_preview.xml"
launch_fixture_state "flow3_downloading" "${DUMP_DIR}/flow3_downloading.xml"
launch_fixture_state "flow3_cancelled" "${DUMP_DIR}/flow3_cancelled.xml"

python3 - "${DUMP_DIR}" "${JSON_REPORT}" "${HTML_REPORT}" "${TALKBACK_INSTALLED}" <<'PYEOF'
import html
import json
import sys
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from pathlib import Path

dump_dir = Path(sys.argv[1])
json_path = Path(sys.argv[2])
html_path = Path(sys.argv[3])
talkback_installed = sys.argv[4] == "true"

flow_specs = [
    (
        "flow1_initial",
        "android-flow1",
        [
            ("flow1_header", "公开视频提取", "SC 1.3.1"),
            ("flow1_paste_btn", "粘贴", "SC 4.1.2"),
            ("flow1_clear_btn", "清空", "SC 4.1.2"),
            ("flow1_extract_btn", "提取视频", "SC 4.1.2"),
            ("flow1_clear_cookies_btn", "清除登录态", "SC 4.1.2"),
        ],
    ),
    (
        "flow1_error",
        "android-flow1",
        [
            ("flow1_error_heading", "解析未成功", "SC 4.1.3"),
            ("flow1_error_message", "离线示例解析失败", "SC 4.1.3"),
            ("flow1_browser_fallback_btn", "在内置浏览器打开嗅探", "SC 4.1.2"),
        ],
    ),
    (
        "flow2_preview",
        "android-flow2",
        [
            ("flow2_video_title", "离线无障碍测试示例视频", "SC 1.3.1"),
            ("flow2_preview_btn", "点击在线预览", "SC 4.1.2"),
            ("flow2_download_btn", "多线程保存到相册", "SC 4.1.2"),
            ("flow2_copy_direct_btn", "复制直链", "SC 4.1.2"),
        ],
    ),
    (
        "flow3_downloading",
        "android-flow3",
        [
            ("flow3_cancel_btn", "取消下载", "SC 4.1.2"),
            ("flow3_progress_text", "下载中 45%", "SC 4.1.3"),
            ("flow3_foreground_hint", "已开启前台保活服务", "SC 4.1.3"),
        ],
    ),
    (
        "flow3_cancelled",
        "android-flow3",
        [
            ("flow3_cancelled_status", "已取消下载", "SC 4.1.3"),
            ("flow3_post_cancel_download_btn", "多线程保存到相册", "SC 4.1.2"),
        ],
    ),
]

checks = []
failed = 0
total_nodes = 0
flow_summaries = {}

for state_key, flow_id, expected_controls in flow_specs:
    dump_path = dump_dir / f"{state_key}.xml"
    tree = ET.parse(dump_path)
    root = tree.getroot()
    nodes = list(root.iter("node"))
    total_nodes += len(nodes)

    texts = {n.attrib.get("text", "") for n in nodes if n.attrib.get("text")}
    descs = {n.attrib.get("content-desc", "") for n in nodes if n.attrib.get("content-desc")}
    all_labels = texts | descs

    state_failed = 0
    for check_id, label, wcag in expected_controls:
        present = any(label in item for item in all_labels)
        status = "passed" if present else "failed"
        if not present:
            failed += 1
            state_failed += 1
        checks.append({
            "id": check_id,
            "flow_id": flow_id,
            "state": state_key,
            "label": label,
            "wcag": wcag,
            "status": status,
            "details": (
                f"Found '{label}' in {state_key} UI accessibility tree"
                if present
                else f"Missing '{label}' in {state_key} UI accessibility tree"
            ),
        })
    flow_summaries[state_key] = {
        "flow_id": flow_id,
        "node_count": len(nodes),
        "passed": len(expected_controls) - state_failed,
        "failed": state_failed,
    }

report = {
    "surface": "android-talkback-flows-hierarchy",
    "generated_at": datetime.now(timezone.utc).isoformat(),
    "talkback_service_installed": talkback_installed,
    "node_count": total_nodes,
    "states": flow_summaries,
    "summary": {
        "total_checks": len(checks),
        "passed": len(checks) - failed,
        "failed": failed,
        "gate_passed": failed == 0,
    },
    "checks": checks,
}

json_path.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")

rows = []
for c in checks:
    cls = "pass" if c["status"] == "passed" else "fail"
    rows.append(
        f"<tr><td><code>{html.escape(c['flow_id'])}</code></td>"
        f"<td><code>{html.escape(c['state'])}</code></td>"
        f"<td><code>{html.escape(c['id'])}</code></td>"
        f"<td>{html.escape(c['label'])}</td>"
        f"<td>{html.escape(c['wcag'])}</td>"
        f"<td class='{cls}'>{html.escape(c['status'])}</td>"
        f"<td>{html.escape(c['details'])}</td></tr>"
    )

html_doc = f"""<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <title>Android TalkBack Flows Verification Report</title>
  <style>
    body {{ font-family: system-ui, sans-serif; margin: 24px; background: #0f172a; color: #e2e8f0; }}
    table {{ width: 100%; border-collapse: collapse; margin-top: 16px; }}
    th, td {{ border: 1px solid #334155; padding: 8px 10px; text-align: left; }}
    th {{ background: #1e293b; }}
    .pass {{ color: #34d399; font-weight: 600; }}
    .fail {{ color: #f87171; font-weight: 700; }}
  </style>
</head>
<body>
  <h1>Android TalkBack Flows Verification Report</h1>
  <p>Generated: {html.escape(report['generated_at'])} | TalkBack installed: <strong>{talkback_installed}</strong> | States checked: <strong>{len(flow_specs)}</strong> | Nodes scanned: <strong>{total_nodes}</strong></p>
  <table>
    <thead><tr><th>Flow</th><th>State</th><th>Check ID</th><th>Expected Label</th><th>WCAG 2.2</th><th>Status</th><th>Details</th></tr></thead>
    <tbody>{''.join(rows)}</tbody>
  </table>
</body>
</html>
"""
html_path.write_text(html_doc, encoding="utf-8")

if failed > 0:
    print(f"ERROR: {failed} TalkBack accessibility tree checks failed", file=sys.stderr)
    sys.exit(1)
print(f"OK: All {len(checks)} TalkBack accessibility tree checks passed across {len(flow_specs)} states.")
PYEOF
