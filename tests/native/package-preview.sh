#!/usr/bin/env bash
# Keep the exact pair produced by connectedDebugAndroidTest, not a rebuild
# signed with a different runner's debug key. Run from the repository root.
set -euo pipefail
tools=$(find "${ANDROID_HOME:?}/build-tools" -mindepth 1 -maxdepth 1 -type d |
    sort -V | tail -n 1)
[[ -x "$tools/aapt" && -x "$tools/apksigner" ]]
app=android/app/build/outputs/apk/debug/app-debug.apk
test_apk=android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk

info=$("$tools/aapt" dump badging "$app")
grep -F "package: name='dev.codexui.preview'" <<<"$info"
grep -E "^application(-label:|: label=)'Codex UI Preview'" <<<"$info"
grep -F "launchable-activity: name='dev.codexui.MainActivity'" <<<"$info"
"$tools/aapt" dump badging "$test_apk" | grep -F "package: name='dev.codexui.preview.test'"
"$tools/aapt" dump xmltree "$test_apk" AndroidManifest.xml |
    grep -E 'android:targetPackage[^=]*="dev\.codexui\.preview"'

signer() {
    "$tools/apksigner" verify --print-certs "$1" |
        awk '/^Signer #1 certificate SHA-256 digest:/ {print $NF}'
}
app_signer=$(signer "$app")
test_signer=$(signer "$test_apk")
[[ "$app_signer" =~ ^[0-9a-fA-F]{64}$ && "$app_signer" == "$test_signer" ]]

mkdir -p dist/preview
cp "$app" dist/preview/codex-ui-preview.apk
cp "$test_apk" dist/preview/codex-ui-preview-test.apk
cd dist/preview
sha256sum codex-ui-preview.apk codex-ui-preview-test.apk | tee SHA256SUMS
