#!/usr/bin/env bash
# CI only. Instrumentation runs both peers on the emulator's own loopback.
set -euo pipefail
mode=${1:-single}
runner_filter=$(python3 -B tests/native/ui_suites.py filter "$mode")
comparison_status=0
if [[ $mode == compare ]]; then
    # Compare identical focused runs, never a filtered run against the full suite.
    for pass in 1-baseline 2-current 3-current 4-baseline; do
        task=(connectedPerformanceAndroidTest)
        if [[ $pass == *-baseline ]]; then task=(-PcodexCompareDebug=true connectedDebugAndroidTest); fi
        evidence="$PWD/perf-pairs/$pass"
        mkdir -p "$evidence"
        pushd android >/dev/null
        echo "Performance pass $pass"
        adb logcat -c
        gradle -PcodexPreview=perf "${task[@]}" --rerun --build-cache --daemon \
          '-Pandroid.testInstrumentationRunnerArguments.class=dev.codexui.DirectUiTest#streamAcrossSurfaces,dev.codexui.ChatPerformanceTest#expandedLogsAndLongChatFrameSamples,dev.codexui.ChatPerformanceTest#thousandRepliesWithThirtyStreamingLogs,dev.codexui.MarkdownUiTest#longCodeStreamCoalescesWhileReadingEarlierLines,dev.codexui.ListRendererTest#plainTextScroll' \
          || comparison_status=$?
        adb logcat -d -v raw CodexUiMarkdown:I CodexUiChat:I "*:S" | tee "$evidence/metrics.txt"
        # Isolate evidence and force fresh results even for two consecutive runs
        # of the same build. Never reuse a preceding pass after a failure.
        for output in app/build/outputs/{androidTest-results/connected,connected_android_test_additional_output}; do
            if [[ -d $output ]]; then mv "$output" "$evidence/"; fi
        done
        popd >/dev/null
        if (( comparison_status )); then
            echo "::error::$pass failed; running full candidate suite for diagnostics only"
            break
        fi
    done
fi
cd android
adb logcat -c
metrics() { adb logcat -d -v raw CodexUiD8:I CodexUiHistory:I CodexUiMarkdown:I CodexUiChat:I "*:S" | tee stream-metrics.txt; }
trap metrics EXIT
runner_args=()
if [[ -n $runner_filter ]]; then runner_args+=("$runner_filter"); fi
gradle -PcodexPreview=perf connectedPerformanceAndroidTest --rerun --build-cache --daemon "${runner_args[@]}"
trap - EXIT
metrics
python3 -B ../tests/native/ui_suites.py verify "$mode"
case "$mode" in
    single|quick|compare) ;;
    *) exit 0 ;; # Focused runs do not include the screenshot and storage suites.
esac
python3 - "$mode" <<'PY'
import sys
from pathlib import Path

for theme in ("light", "dark"):
    name = f"chat-{theme}.png"
    images = list(Path("app/build/outputs/connected_android_test_additional_output").rglob(name))
    if len(images) != 1 or not images[0].read_bytes().startswith(b"\x89PNG\r\n\x1a\n"):
        raise SystemExit(f"Missing chat screenshot: {name}")

# performance.py checks all chat, renderer and surface rounds in full runs.
# Storage, paging, selection and dispatch still run in quick mode.
chat = []
if sys.argv[1] != "quick":
    samples, = Path("app/build/outputs/connected_android_test_additional_output").rglob("chat-frames.txt")
    chat = samples.read_text().splitlines()

storage, = Path("app/build/outputs/connected_android_test_additional_output").rglob("stream-storage.txt")
measurements = storage.read_text().splitlines()
expected = {(mode, r) for mode in ("copy", "chunks", "ordered") for r in range(1, 4)}
for line in measurements:
    fields = dict(pair.split("=") for pair in line.split())
    expected.remove((fields.pop("storage"), int(fields.pop("round"))))
    if ([int(fields[k]) for k in ("rows", "tools", "updates")] != [1000, 30, 2400]
            or int(fields["elapsedUs"]) <= 0 or int(fields["allocatedBytes"]) <= 0 or int(fields["gc"]) < 0):
        raise SystemExit(f"Invalid storage sample: {line}")
if expected:
    raise SystemExit(f"Missing storage samples: {sorted(expected)}")
pagination, = Path("app/build/outputs/connected_android_test_additional_output").rglob("history-pages.txt")
pages = pagination.read_text().splitlines()
expected = {(mode, r) for mode in ("true", "false") for r in range(1, 5)}
for line in pages:
    fields = dict(pair.split("=") for pair in line.split())
    expected.remove((fields["pageOnly"], int(fields["round"])))
    if (int(fields["pages"]) != 30 or int(fields["rows"]) != 2971 or int(fields["elapsedUs"]) <= 0
            or int(fields["allocatedBytes"]) <= 0 or int(fields["gc"]) < 0):
        raise SystemExit(f"Invalid pagination sample: {line}")
if expected:
    raise SystemExit(f"Missing pagination samples: {sorted(expected)}")
selection, = Path("app/build/outputs/connected_android_test_additional_output").rglob("history-selection.txt")
toggles = selection.read_text().splitlines()
expected = {(mode, r) for mode in ("true", "false") for r in range(1, 5)}
for line in toggles:
    fields = dict(pair.split("=") for pair in line.split())
    expected.remove((fields["incremental"], int(fields["round"])))
    if (int(fields["rows"]) != 1000 or int(fields["taps"]) != 600 or int(fields["elapsedUs"]) <= 0
            or int(fields["allocatedBytes"]) <= 0 or int(fields["gc"]) < 0):
        raise SystemExit(f"Invalid selection sample: {line}")
if expected:
    raise SystemExit(f"Missing selection samples: {sorted(expected)}")
dispatch, = Path("app/build/outputs/connected_android_test_additional_output").rglob("stream-dispatch.txt")
bursts = dispatch.read_text().splitlines()
expected = {(sliced, r) for sliced in ("true", "false") for r in range(1, 5)}
for line in bursts:
    fields = dict(pair.split("=") for pair in line.split())
    sliced = fields["sliced"]
    expected.remove((sliced, int(fields["round"])))
    position = int(fields["atProbe"])
    if (int(fields["processed"]) != 600 or int(fields["totalUs"]) <= 0 or int(fields["waitUs"]) <= 0
            or not (1 <= position <= 32 if sliced == "true" else position == 600)):
        raise SystemExit(f"Invalid dispatch sample: {line}")
if expected:
    raise SystemExit(f"Missing dispatch samples: {sorted(expected)}")
text, = Path("app/build/outputs/connected_android_test_additional_output").rglob("stream-text.txt")
edits = text.read_text().splitlines()
expected = {(mode, period, chunks, r) for mode in ("reply", "log") for period in (1, 32)
            for chunks in ("true", "false") for r in range(1, 5)}
for line in edits:
    fields = dict(pair.split("=") for pair in line.split())
    period = int(fields["readEvery"])
    expected.remove((fields["text"], period, fields["chunks"], int(fields["round"])))
    if (int(fields["deltas"]) != 600 or int(fields["reads"]) != (600 + period - 1) // period
            or int(fields["elapsedUs"]) <= 0 or int(fields["allocatedBytes"]) <= 0 or int(fields["gc"]) < 0):
        raise SystemExit(f"Invalid text sample: {line}")
if expected:
    raise SystemExit(f"Missing text samples: {sorted(expected)}")
with Path("stream-metrics.txt").open("a") as metrics:
    for line in (*chat, *measurements, *pages, *toggles, *bursts, *edits):
        print(line)
        print(line, file=metrics)
PY
if [[ $mode == quick ]]; then
    echo "Quick UI regression passed; full frame samples and APK packaging not requested."
    exit 0
fi
if (( comparison_status )); then
    echo "No matched samples: comparison instrumentation failed" >&2
    exit "$comparison_status"
fi
python3 -B ../tests/native/performance.py "$mode" | tee -a stream-metrics.txt
