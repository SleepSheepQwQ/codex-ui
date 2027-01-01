#!/usr/bin/env bash
# CI only. Instrumentation runs both peers on the emulator's own loopback.
set -euo pipefail
preview=${CODEX_PREVIEW:-instant}
[[ $preview == instant || $preview == agentfix ]]
export CODEX_PREVIEW=$preview
cd android
[[ ${GITHUB_ACTIONS:-} == true && $(adb get-serialno) =~ ^emulator-[0-9]+$ ]]
recording=$(adb shell mktemp /data/local/tmp/d35.XXXXXXXX | tr -d '\r')
[[ $recording =~ ^/data/local/tmp/d35\.[a-zA-Z0-9]+$ ]]
adb logcat -c
metrics() {
    {
        adb shell dumpsys window -a | tr -d '\r' | grep -F 'Animation settings:'
        adb logcat -d -v raw CodexUiD8:I CodexUiHistory:I CodexUiMarkdown:I CodexUiFrames:I "*:S"
    } | tee stream-metrics.txt
}
trap metrics EXIT
gradle "-PcodexPreview=$preview" "-Pandroid.testInstrumentationRunnerArguments.d35Frames=$recording" \
    connectedDebugAndroidTest --no-daemon
trap - EXIT
metrics
adb pull "$recording" d35.frames
python3 -B ../tests/native/overlay_frames.py d35.frames stream-metrics.txt overlay-frames
# API 34 WindowManager reports both the configured scales and any global override.
grep -Eq '^ *Animation settings: disabled=false window=1\.0 transition=1\.0 animator=1\.0$' stream-metrics.txt
grep -Eq 'rows=200 deltas=600 elapsedMs=[0-9]+ missing=0 duplicates=0 invalid=0' stream-metrics.txt
# Require actual frame reports, not a speed threshold on a shared emulator.
grep -Eq '^rows=200 frames=[1-9][0-9]* p95Us=[1-9][0-9]* droppedReports=[0-9]+$' stream-metrics.txt
grep -Eq '^codeDeltas=120 parses=[1-9][0-9]* parseUs=[1-9][0-9]* elapsedMs=[0-9]+$' stream-metrics.txt
python3 - <<'PY'
from pathlib import Path
import os
import re
from xml.etree import ElementTree

required = {("dev.codexui.DirectUiTest", name) for name in (
    "streamAndScroll", "selectModelSaveAndRunPlugin",
    "resumeAfterRestartKeepsDraft", "steerAnswerDeclineAndInterrupt",
    "historySupportsPerThreadConfigurationAndBatchArchive",
    "deletionRequiresCurrentSelectionAndRetainsOnlyFailedRows",
    "newThreadsRemainVisibleBeforeIndexing",
    "longPressSelectsWithoutOpeningAndScrollingKeepsTheSameIds",
    "crossSectionSelectionStaysPutDuringChatDeltas",
    "streamingActivityAttachesBelowReplyAndCollapsesWithoutLosingOutput",
    "openOutputFollowsStreamingReplyAndShowsTurnInterruption",
    "drawerRoundTripKeepsOutputOpenWhileReplyArrives",
    "toolResultsMatchInPreviewResumeAndLiveCorrections",
    "previewAndResumeShowFailedTurnWithoutSharingExpansion",
    "previewOpensBeforeDataAndIgnoresLateResponses",
    "compactComposerKeepsInputAndTurnActionsReachable",
    "displayScaleCanBePreviewedSavedCancelledAndResetWithoutReconnecting",
    "sideDrawerRoutesPagesAndBackPreservesDraftAndRequests",
    "implicitAndPluginStartsSurviveEmptyAndFailedRefreshes",
)}
required.add(("dev.codexui.ThemeUiTest", "conversationFollowsSystemTheme"))
required.add(("dev.codexui.ThemeUiTest", "globalAndLocalScalingChangeOnlyTheExpectedMessages"))
required.add(("dev.codexui.ThemeUiTest", "narrowHistoryKeepsTitleAndPreviewUsableDuringSelection"))
required.add(("dev.codexui.ThemeUiTest", "previewWindowAndControlsFollowNightMode"))
required.add(("dev.codexui.ThemeUiTest", "offlineDemoKeepsOutputAndRestoresDraft"))
required.add(("dev.codexui.ThemeUiTest", "processAndOutputToggleOnConsecutiveFrames"))
required.add(("dev.codexui.ThemeUiTest", "newestActivityStaysVisibleWhileReviewingEarlierSteps"))
required.add(("dev.codexui.ThemeUiTest", "activityTapsOnlyToggleTheirOwnGroupOrTheRightArrow"))
required.add(("dev.codexui.ThemeUiTest", "offlineListPreviewsMarkdownAndKeepsSelectionSeparateFromPlayback"))
required.add(("dev.codexui.ThemeUiTest", "menuNavigatesAndDismissesOnTheFirstFrame"))
required.add(("dev.codexui.ThemeUiTest", "menuBackRestoresFocusAndLeavesSlashSuggestionsOpen"))
required.add(("dev.codexui.ThemeUiTest", "floatingMenusAndDialogsAreVisibleAtTheirFinalState"))
required.add(("dev.codexui.ThemeUiTest", "controlsKeepFirstFramePaintAndGeometry"))
required.add(("dev.codexui.ThemeUiTest", "drawerItemsRespectIndependentScaleAndTouchTargets"))
required.add(("dev.codexui.ThemeUiTest", "shortDrawerScrollsToPluginsAtLargeScale"))
required.add(("dev.codexui.OverlayFrameTest", "nestedMenuAndDialogRestoreTheUnderlyingPage"))
required.update({("dev.codexui.TaskBoardUiTest", name) for name in (
    "enteringAndEditingAddressRemainOfflineUntilExplicitRead",
    "pauseNeedsConfirmationAndResumeUsesTheReturnedRevision",
    "failedWriteLocksBothActionsUntilAnExplicitSuccessfulRead",
    "changingAddressCancelsPendingWriteAndClearsItsSnapshot",
    "offlineDrawerTaskBoardReturnsToChatWithoutLosingDraft",
)})
required.add(("dev.codexui.MarkdownUiTest", "narrowMarkdownCopiesExactTextAndConfirmsLinksInBothThemes"))
required.add(("dev.codexui.MarkdownUiTest", "longCodeStreamCoalescesWhileReadingEarlierLines"))
required.add(("dev.codexui.MarkdownUiTest", "wideTableScrollsTogetherAndRawModePreservesTheSource"))
if os.environ.get("CODEX_PREVIEW") == "agentfix":
    source = Path("app/src/androidTest/java/dev/codexui/AgentFixTest.kt").read_text()
    names = set(re.findall(r"@Test\s+(?:public\s+)?fun\s+(\w+)\s*\(", source))
    if not names:
        raise SystemExit("AgentFixTest has no discoverable @Test methods")
    required.update(("dev.codexui.AgentFixTest", name) for name in names)
for report in Path("app/build/outputs/androidTest-results/connected").rglob("TEST-*.xml"):
    for case in ElementTree.parse(report).iter("testcase"):
        key = (case.get("classname"), case.get("name"))
        if key not in required:
            continue
        if any(case.find(tag) is not None for tag in ("skipped", "failure", "error")):
            raise SystemExit(f"Compose test did not pass: {key}")
        print(f"{case.get('name')}: {case.get('time')}s")
        required.remove(key)
if required:
    raise SystemExit(f"Missing passing Compose tests: {sorted(required)}")
PY

# Preserve the exact debug app/test pair from the complete agentfix suite.
# The existing Instant workflow still runs its separate performance baseline.
if [[ $preview == agentfix ]]; then
    exit 0
fi

# Keep the complete Instant run and its APK pair intact. Sample only the
# isolated, non-debuggable Perf target. Require paired data, not a speed gate.
python3 -B ../tests/native/test_long_chat.py
python3 -B ../tests/native/test_real_clock.py
gradle -PcodexPreview=perf connectedPerformanceAndroidTest --no-daemon \
    '-Pandroid.testInstrumentationRunnerArguments.class=dev.codexui.LongChatBaselineTest,dev.codexui.LongChatRealClockTest'
python3 -B ../tests/native/long_chat.py | tee -a stream-metrics.txt
python3 -B ../tests/native/real_clock.py | tee -a stream-metrics.txt
