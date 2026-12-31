#!/usr/bin/env bash
# CI only. Both steps run on the same disposable Linux runner. Use the same
# checkout, debug signer and Gradle daemon for assembly and connected tests.
set -euo pipefail
case "${1:-}" in
  start)
    build_dir=$(mktemp -d "${RUNNER_TEMP:?}/preview.XXXXXXXX")
    echo "CODEX_PREVIEW_BUILD=$build_dir" >> "${GITHUB_ENV:?}"
    cd android
    (
      result=0
      gradle -PcodexPreview=perf assemblePerformance assemblePerformanceAndroidTest --build-cache --daemon || result=$?
      echo "$result" > "$build_dir/result.tmp"
      mv "$build_dir/result.tmp" "$build_dir/result"
    ) </dev/null > "$build_dir/gradle.log" 2>&1 &
    echo "$!" > "$build_dir/pid"
    ;;
  join)
    # A later Actions step cannot use shell wait on the first step's child.
    build_dir=${CODEX_PREVIEW_BUILD:?}
    pid=$(<"$build_dir/pid")
    until [[ -f "$build_dir/result" ]]; do
      if (( SECONDS >= 600 )) || ! kill -0 "$pid" 2>/dev/null; then
        [[ -f "$build_dir/result" ]] && break
        echo "Preview compiler stopped or timed out without a result" >&2
        exit 1
      fi
      sleep 1
    done
    cat "$build_dir/gradle.log"
    echo "Emulator ready; waited ${SECONDS}s for preview compilation"
    [[ $(<"$build_dir/result") == 0 ]]
    ;;
  *) echo "Usage: $0 start|join" >&2; exit 2 ;;
esac
