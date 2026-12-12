#!/usr/bin/env bash
set -euo pipefail

# Repeatable Android TalkBack / Accessibility hierarchy fixture verification script.
# Runs offline against an attached Android emulator or device (API 34 recommended).

APP_ID="com.videoextractor.app"
MAIN_ACTIVITY="${APP_ID}/.MainActivity"
REPORT_DIR="${TALKBACK_REPORT_DIR:-android/app/build/reports/a11y}"
APK_PATH="${ANDROID_DEBUG_APK:-android/app/build/outputs/apk/debug/app-debug.apk}"
MAX_ATTEMPTS="${TALKBACK_MAX_ATTEMPTS:-2}"

mkdir -p "${REPORT_DIR}"
JSON_REPORT="${REPORT_DIR}/talkback_flows_report.json"
HTML_REPORT="${REPORT_DIR}/talkback_flows_report.html"
DUMP_LOCAL="${REPORT_DIR}/window_dump.xml"

if ! command -v adb >/dev/null 2>&1; then
  echo "ERROR: adb is not installed or not in PATH" >&2
  exit 1
fi

echo "==> Waiting for Android device/emulator..."
adb wait-for-device
adb shell settings put global window_animation_scale 0 || true
adb shell settings put global transition_animation_scale 0 || true
adb shell settings put global animator_duration_scale 0 || true

if [ -f "${APK_PATH}" ]; then
  echo "==> Installing debug APK: ${APK_PATH}"
  adb install -r "${APK_PATH}"
fi

# Check whether Google TalkBack is available on this emulator image
TALKBACK_COMPONENT="com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService"
TALKBACK_INSTALLED="false"
if adb shell pm list packages | grep -q "com.google.android.marvin.talkback"; then
  TALKBACK_INSTALLED="true"
  echo "==> Enabling TalkBack accessibility service..."
  adb shell settings put secure enabled_accessibility_services "${TALKBACK_COMPONENT}" || true
  adb shell settings put secure accessibility_enabled 1 || true
else
  echo "==> TalkBack package not preinstalled on this AOSP image; verifying accessibility tree via uiautomator."
fi

cleanup() {
  if [ "${TALKBACK_INSTALLED}" = "true" ]; then
    adb shell settings put secure accessibility_enabled 0 || true
  fi
  # Pull any ATF JSON report produced by connectedDebugAndroidTest
  adb pull "/sdcard/Android/data/${APP_ID}/files/a11y/android_atf_report.json" "${REPORT_DIR}/android_atf_report.json" 2>/dev/null || true
}
trap cleanup EXIT

dump_hierarchy() {
  local attempt=1
  while [ "${attempt}" -le "${MAX_ATTEMPTS}" ]; do
    if adb shell uiautomator dump /sdcard/window_dump.xml >/dev/null 2>&1 && \
       adb pull /sdcard/window_dump.xml "${DUMP_LOCAL}" >/dev/null 2>&1; then
      return 0
    fi
    attempt=$((attempt + 1))
    sleep 2
  done
  return 1
}

echo "==> Launching ${MAIN_ACTIVITY}..."
adb shell am force-stop "${APP_ID}" || true
adb shell am start -W -n "${MAIN_ACTIVITY}"
sleep 2

dump_hierarchy

python3 - "${DUMP_LOCAL}" "${JSON_REPORT}" "${HTML_REPORT}" "${TALKBACK_INSTALLED}" <<'PYEOF'
import html
import json
import sys
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from pathlib import Path

dump_path = Path(sys.argv[1])
json_path = Path(sys.argv[2])
html_path = Path(sys.argv[3])
talkback_installed = sys.argv[4] == "true"

tree = ET.parse(dump_path)
root = tree.getroot()
nodes = list(root.iter("node"))

texts = {n.attrib.get("text", "") for n in nodes if n.attrib.get("text")}
descs = {n.attrib.get("content-desc", "") for n in nodes if n.attrib.get("content-desc")}
all_labels = texts | descs

expected_controls = [
    ("flow1_header", "公开视频提取", "SC 1.3.1"),
    ("flow1_paste_btn", "粘贴", "SC 4.1.2"),
    ("flow1_clear_btn", "清空", "SC 4.1.2"),
    ("flow1_extract_btn", "提取视频", "SC 4.1.2"),
    ("flow1_clear_cookies_btn", "清除登录态", "SC 4.1.2"),
]

checks = []
failed = 0
for check_id, label, wcag in expected_controls:
    present = any(label in item for item in all_labels)
    status = "passed" if present else "failed"
    if not present:
        failed += 1
    checks.append({
        "id": check_id,
        "label": label,
        "wcag": wcag,
        "status": status,
        "details": f"Found '{label}' in UI accessibility tree" if present else f"Missing '{label}' in UI accessibility tree",
    })

report = {
    "surface": "android-talkback-emulator",
    "generated_at": datetime.now(timezone.utc).isoformat(),
    "talkback_service_installed": talkback_installed,
    "node_count": len(nodes),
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
        f"<tr><td><code>{html.escape(c['id'])}</code></td>"
        f"<td>{html.escape(c['label'])}</td>"
        f"<td>{html.escape(c['wcag'])}</td>"
        f"<td class='{cls}'>{html.escape(c['status'])}</td>"
        f"<td>{html.escape(c['details'])}</td></tr>"
    )

html_doc = f"""<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <title>Android TalkBack Fixture Verification Report</title>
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
  <h1>Android TalkBack Fixture Verification Report</h1>
  <p>Generated: {html.escape(report['generated_at'])} | TalkBack installed: <strong>{talkback_installed}</strong> | Nodes scanned: <strong>{len(nodes)}</strong></p>
  <table>
    <thead><tr><th>Check ID</th><th>Expected Label</th><th>WCAG 2.2</th><th>Status</th><th>Details</th></tr></thead>
    <tbody>{''.join(rows)}</tbody>
  </table>
</body>
</html>
"""
html_path.write_text(html_doc, encoding="utf-8")

if failed > 0:
    print(f"ERROR: {failed} TalkBack accessibility tree checks failed", file=sys.stderr)
    sys.exit(1)
print(f"OK: All {len(checks)} TalkBack accessibility tree checks passed.")
PYEOF
