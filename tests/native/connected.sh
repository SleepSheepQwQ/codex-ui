#!/usr/bin/env bash
# CI only. Instrumentation runs both peers on the emulator's own loopback.
set -euo pipefail
cd android
adb logcat -c
metrics() { adb logcat -d -v raw CodexUiD8:I CodexUiHistory:I CodexUiMarkdown:I CodexUiChat:I "*:S" | tee stream-metrics.txt; }
trap metrics EXIT
gradle -PcodexPreview=chat connectedDebugAndroidTest --no-daemon
trap - EXIT
metrics
grep -Eq 'rows=200 deltas=600 elapsedMs=[0-9]+ missing=0 duplicates=0 invalid=0' stream-metrics.txt
# Require actual frame reports, not a speed threshold on a shared emulator.
grep -Eq '^rows=200 frames=[1-9][0-9]* p95Us=[1-9][0-9]* droppedReports=[0-9]+$' stream-metrics.txt
grep -Eq '^codeDeltas=120 parses=[1-9][0-9]* parseUs=[1-9][0-9]* elapsedMs=[0-9]+$' stream-metrics.txt
python3 - <<'PY'
from pathlib import Path
from xml.etree import ElementTree

required = {("dev.codexui.DirectUiTest", name) for name in (
    "chatReadingSampleInBothThemes",
    "streamAndScroll", "selectModelSaveAndRunPlugin",
    "resumeAfterRestartKeepsDraft", "steerAnswerDeclineAndInterrupt",
    "historySupportsPerThreadConfigurationAndBatchArchive",
    "deletionRequiresCurrentSelectionAndRetainsOnlyFailedRows",
    "newThreadsRemainVisibleBeforeIndexing",
    "longPressSelectsWithoutOpeningAndScrollingKeepsTheSameIds",
    "crossSectionSelectionStaysPutDuringChatDeltas",
    "streamingActivityAttachesBelowReplyAndCollapsesWithoutLosingOutput",
    "openOutputFollowsStreamingReplyAndShowsTurnInterruption",
    "expandedOutputSurvivesNavigationButStaysLocalToTheActiveChat",
    "previewAndResumeShowFailedTurnWithoutSharingExpansion",
    "compactComposerKeepsInputAndTurnActionsReachable",
    "narrowChatKeepsTitleActionsAndWrappedMessagesAboveTheComposer",
    "displayScaleCanBePreviewedSavedCancelledAndResetWithoutReconnecting",
    "settingsKeepsDraftLiveUsageAndApprovalsAcrossPages",
    "settingsRechecksSavedChoiceOnSameEndpointBeforeShowingIt",
    "settingsKeepsChatScrollAndTracksOnlyActivePluginJobs",
    "scriptDraftRequiresConfirmationOnSwitchAndBothBackActions",
    "rawReplyPreferenceChangesOnlyPresentation",
    "implicitAndPluginStartsSurviveEmptyAndFailedRefreshes",
)}
required.add(("dev.codexui.ThemeUiTest", "conversationFollowsSystemTheme"))
required.add(("dev.codexui.ThemeUiTest", "globalAndLocalScalingChangeOnlyTheExpectedMessages"))
required.add(("dev.codexui.ThemeUiTest", "narrowHistoryKeepsTitleAndPreviewUsableDuringSelection"))
required.add(("dev.codexui.ThemeUiTest", "previewWindowAndControlsFollowNightMode"))
required.add(("dev.codexui.ThemeUiTest", "offlineSettingsScrollAndReturnWithoutOpeningAConnection"))
required.add(("dev.codexui.MarkdownUiTest", "narrowMarkdownCopiesExactTextAndConfirmsLinksInBothThemes"))
required.add(("dev.codexui.MarkdownUiTest", "longPressCopiesSelectedWordWithoutReplacingTheWholeReplyAction"))
required.add(("dev.codexui.MarkdownUiTest", "toolCopyTracksTheVisibleItemAndWarnsBeforeCopyingATruncatedTail"))
required.add(("dev.codexui.MarkdownUiTest", "scaledOutputActionsStaySeparateInBothThemes"))
required.add(("dev.codexui.MarkdownUiTest", "longCodeStreamCoalescesWhileReadingEarlierLines"))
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
for theme in ("light", "dark"):
    name = f"chat-{theme}.png"
    images = list(Path("app/build/outputs/connected_android_test_additional_output").rglob(name))
    if len(images) != 1 or not images[0].read_bytes().startswith(b"\x89PNG\r\n\x1a\n"):
        raise SystemExit(f"Missing chat screenshot: {name}")
PY
