#!/usr/bin/env bash
# Keep the exact pair produced by connectedPerformanceAndroidTest, not a rebuild
# signed with a different runner's debug key. Run from the repository root.
set -euo pipefail
tools=$(find "${ANDROID_HOME:?}/build-tools" -mindepth 1 -maxdepth 1 -type d |
    sort -V | tail -n 1)
analyzer="$ANDROID_HOME/cmdline-tools/latest/bin/apkanalyzer"
[[ -x "$analyzer" && -x "$tools/apksigner" ]]
app=android/app/build/outputs/apk/performance/app-performance.apk
test_apk=android/app/build/outputs/apk/androidTest/performance/app-performance-androidTest.apk

python3 tests/native/verify_preview.py "$analyzer" "$tools/apksigner" "$app" "$test_apk"

mkdir -p dist/preview
cp "$app" dist/preview/codex-ui-preview.apk
cp "$test_apk" dist/preview/codex-ui-preview-test.apk
cd dist/preview
sha256sum codex-ui-preview.apk codex-ui-preview-test.apk | tee SHA256SUMS
