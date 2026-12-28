#!/usr/bin/env bash
# Keep the exact pair produced by connectedDebugAndroidTest, not a rebuild
# signed with a different runner's debug key. Run from the repository root.
set -euo pipefail
tools=$(find "${ANDROID_HOME:?}/build-tools" -mindepth 1 -maxdepth 1 -type d |
    sort -V | tail -n 1)
analyzer="$ANDROID_HOME/cmdline-tools/latest/bin/apkanalyzer"
[[ -x "$analyzer" && -x "$tools/apksigner" ]]
app=android/app/build/outputs/apk/debug/app-debug.apk
test_apk=android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk

# Read the packaged manifests directly. aapt dump badging tries to resolve
# @android:drawable/sym_def_app_icon against the APK's own resources and fails.
python3 - "$analyzer" "$app" "$test_apk" <<'PY'
import subprocess
import sys
from xml.etree import ElementTree as ET

analyzer, app, tests = sys.argv[1:]
android = "{http://schemas.android.com/apk/res/android}"
preview = "dev.codexui.preview"

def manifest(path, expected):
    data = subprocess.check_output([analyzer, "manifest", "print", path])
    root = ET.fromstring(data)
    if root.get("package") != expected:
        raise SystemExit(f"Expected {expected} in {path}, got {root.get('package')}")
    return root

application = manifest(app, preview).find("application")
if application is None or application.get(android + "label") != "Codex UI Preview":
    raise SystemExit("Wrong preview application label")
activity = application.find(f"activity[@{android}name='dev.codexui.MainActivity']")
if activity is None or activity.get(android + "exported") != "true" or not any(
    intent.find(f"action[@{android}name='android.intent.action.MAIN']") is not None
    and intent.find(f"category[@{android}name='android.intent.category.LAUNCHER']") is not None
    for intent in activity.findall("intent-filter")
):
    raise SystemExit("Preview MainActivity is not a launcher")
targets = manifest(tests, preview + ".test").findall("instrumentation")
if len(targets) != 1 or targets[0].get(android + "targetPackage") != preview:
    raise SystemExit("Instrumentation does not target the preview")
print("Verified preview package, label, launcher and instrumentation target")
PY

signer() {
    "$tools/apksigner" verify --print-certs "$1" |
        awk '/^Signer #1 certificate SHA-256 digest:/ {print $NF}'
}
app_signer=$(signer "$app")
test_signer=$(signer "$test_apk")
[[ "$app_signer" =~ ^[0-9a-fA-F]{64}$ && "$app_signer" == "$test_signer" ]] || {
    echo "Missing or mismatched preview APK signers" >&2
    exit 1
}
echo "Verified matching preview APK signers: $app_signer"

mkdir -p dist/preview
cp "$app" dist/preview/codex-ui-preview.apk
cp "$test_apk" dist/preview/codex-ui-preview-test.apk
cd dist/preview
sha256sum codex-ui-preview.apk codex-ui-preview-test.apk | tee SHA256SUMS
