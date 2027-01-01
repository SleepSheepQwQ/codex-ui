#!/usr/bin/env bash
# Keep the exact pair produced by connectedDebugAndroidTest, not a rebuild
# signed with a different runner's debug key. Run from the repository root.
set -euo pipefail
preview=${CODEX_PREVIEW:-instant}
[[ $preview == instant || $preview == agentfix ]]
tools=$(find "${ANDROID_HOME:?}/build-tools" -mindepth 1 -maxdepth 1 -type d |
    sort -V | tail -n 1)
analyzer="$ANDROID_HOME/cmdline-tools/latest/bin/apkanalyzer"
[[ -x "$analyzer" && -x "$tools/apksigner" ]]
app=android/app/build/outputs/apk/debug/app-debug.apk
test_apk=android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk

python3 tests/native/verify_preview.py "$analyzer" "$tools/apksigner" "$app" "$test_apk" "$preview"

output=dist/preview
artifact=codex-ui-preview
if [[ $preview == agentfix ]]; then
    output=dist/agentfix
    artifact=codex-ui-agentfix
fi
mkdir -p "$output"
cp "$app" "$output/$artifact.apk"
cp "$test_apk" "$output/$artifact-test.apk"
cd "$output"
sha256sum "$artifact.apk" "$artifact-test.apk" | tee SHA256SUMS
