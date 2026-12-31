"""One inventory for AndroidJUnitRunner filters and the resulting XML reports."""
import argparse
from pathlib import Path
import re
from xml.etree import ElementTree


FOCUS = {
    "history": (
        "DirectUiTest#historySupportsPerThreadConfigurationAndBatchArchive",
        "DirectUiTest#deletionRequiresCurrentSelectionAndRetainsOnlyFailedRows",
        "DirectUiTest#newThreadsRemainVisibleBeforeIndexing",
        "DirectUiTest#longPressSelectsWithoutOpeningAndScrollingKeepsTheSameIds",
        "DirectUiTest#sameFrameHistoryActionsPreserveEveryToggle",
        "DirectUiTest#crossSectionSelectionStaysPutDuringChatDeltas",
        "ThemeUiTest#narrowHistoryKeepsTitleAndPreviewUsableDuringSelection",
    ),
    "markdown": (
        "DirectUiTest#rawReplyPreferenceChangesOnlyPresentation",
        "MarkdownUiTest#narrowMarkdownCopiesExactTextAndConfirmsLinksInBothThemes",
        "MarkdownUiTest#plainRepliesSkipParsingUntilMarkupAndResetOnCorrection",
        "MarkdownUiTest#longPressCopiesSelectedWordWithoutReplacingTheWholeReplyAction",
        "MarkdownUiTest#longCodeStreamCoalescesWhileReadingEarlierLines",
    ),
    "tools": (
        "DirectUiTest#streamingActivityAttachesBelowReplyAndCollapsesWithoutLosingOutput",
        "DirectUiTest#openOutputFollowsStreamingReplyAndShowsTurnInterruption",
        "DirectUiTest#expandedOutputSurvivesNavigationButStaysLocalToTheActiveChat",
        "DirectUiTest#previewAndResumeShowFailedTurnWithoutSharingExpansion",
        "DirectUiTest#toolFailuresMatchInPreviewResumeAndLiveCorrections",
        "ThemeUiTest#narrowActivityHighlightsOnlyTheFailedResultInBothThemes",
        "MarkdownUiTest#continuousOutputScalesAndCopiesOneWordAcrossTwoBlocks",
        "MarkdownUiTest#toolCopyTracksTheVisibleItemAndWarnsBeforeCopyingATruncatedTail",
        "MarkdownUiTest#scaledOutputActionsStaySeparateInBothThemes",
        "ChatPerformanceTest#openLogsKeepTheirAnchorAndRefreshAfterFolding",
        "ChatPerformanceTest#thousandRepliesWithThirtyStreamingLogs",
    ),
    "navigation": (
        "DirectUiTest#drawerRoundTripKeepsOutputOpenWhileReplyArrives",
        "DirectUiTest#sideDrawerRoutesPagesAndBackPreservesDraftAndRequests",
        "DirectUiTest#pluginShortcutsAreOptInAndNeverRunOnNavigation",
        "DirectUiTest#settingsKeepsDraftLiveUsageAndApprovalsAcrossPages",
        "DirectUiTest#settingsRechecksSavedChoiceOnSameEndpointBeforeShowingIt",
        "DirectUiTest#settingsKeepsChatScrollAndTracksOnlyActivePluginJobs",
        "DirectUiTest#scriptDraftRequiresConfirmationOnSwitchAndBothBackActions",
        "ThemeUiTest#drawerItemsRespectIndependentScaleAndTouchTargets",
        "ThemeUiTest#shortDrawerScrollsToPluginsAtLargeScale",
        "ThemeUiTest#offlineSettingsScrollAndReturnWithoutOpeningAConnection",
    ),
}
COMMON = ("DirectUiTest#streamAndScroll",)
REGRESSION = (
    "DirectUiTest#chatReadingSampleInBothThemes",
    "DirectUiTest#scriptComputationKeepsInputAndStopAvailable",
    "DirectUiTest#selectModelSaveAndRunPlugin",
    "DirectUiTest#resumeAfterRestartKeepsDraft",
    "DirectUiTest#steerAnswerDeclineAndInterrupt",
    "DirectUiTest#compactComposerKeepsInputAndTurnActionsReachable",
    "DirectUiTest#narrowChatKeepsTitleActionsAndWrappedMessagesAboveTheComposer",
    "DirectUiTest#displayScaleCanBePreviewedSavedCancelledAndResetWithoutReconnecting",
    "DirectUiTest#implicitAndPluginStartsSurviveEmptyAndFailedRefreshes",
    "ThemeUiTest#conversationFollowsSystemTheme",
    "ThemeUiTest#globalAndLocalScalingChangeOnlyTheExpectedMessages",
    "ThemeUiTest#previewWindowAndControlsFollowNightMode",
    "StreamStorageTest#compareSnapshotUpdates",
    "StreamStorageTest#compareHistoryPages",
    "StreamStorageTest#compareHistorySelection",
    "StreamStorageTest#compareStreamText",
    "StreamStorageTest#queuedBurstLetsMainRunBeforeDrain",
)
PERFORMANCE = (
    "DirectUiTest#streamAcrossSurfaces",
    "ChatPerformanceTest#expandedLogsAndLongChatFrameSamples",
    "ListRendererTest#plainTextScroll",
)
QUICK = COMMON + tuple(case for group in FOCUS.values() for case in group) + REGRESSION
FULL = QUICK + PERFORMANCE

# Check the same evidence in a focused run as in a full run for each selected probe.
METRICS = {
    COMMON[0]: r"rows=200 deltas=600 elapsedMs=\d+ missing=0 duplicates=0 invalid=0",
    "DirectUiTest#longPressSelectsWithoutOpeningAndScrollingKeepsTheSameIds":
        r"rows=200 frames=[1-9]\d* p95Us=[1-9]\d* droppedReports=\d+",
    "MarkdownUiTest#longCodeStreamCoalescesWhileReadingEarlierLines":
        r"codeDeltas=120 parses=[1-9]\d* parseUs=[1-9]\d* elapsedMs=\d+",
    "ChatPerformanceTest#thousandRepliesWithThirtyStreamingLogs":
        r"stressRows=1000 open=30 deltas=600 blocks=[1-9]\d* visible=([1-9]|[12]\d)",
}


def selected(mode):
    if mode in ("single", "compare"):
        return FULL
    if mode == "quick":
        return QUICK
    return COMMON + FOCUS[mode]


def runner_filter(mode):
    if mode in ("single", "compare"):
        return ""
    option, cases = ("notClass", PERFORMANCE) if mode == "quick" else ("class", selected(mode))
    return f"-Pandroid.testInstrumentationRunnerArguments.{option}=" + ",".join(
        f"dev.codexui.{case}" for case in cases
    )


def verify(mode, reports, metrics):
    cases = selected(mode)
    remaining = {f"dev.codexui.{case}" for case in cases}
    for report in reports:
        for case in ElementTree.parse(report).iter("testcase"):
            key = f"{case.get('classname')}#{case.get('name')}"
            if key not in remaining:
                raise ValueError(f"Unexpected or duplicate Compose test: {key}")
            if any(case.find(tag) is not None for tag in ("skipped", "failure", "error")):
                raise ValueError(f"Compose test did not pass: {key}")
            remaining.remove(key)
            print(f"{key}: {case.get('time')}s")
    if remaining:
        raise ValueError(f"Missing Compose tests: {sorted(remaining)}")
    for key, pattern in METRICS.items():
        if key in cases and not re.search(f"^{pattern}$", metrics, re.MULTILINE):
            raise ValueError(f"Missing or invalid metrics: {key}")
    print(f"{mode}: {len(cases)} Compose tests passed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("operation", choices=("filter", "verify"))
    parser.add_argument("mode", choices=("single", "quick", "compare", *FOCUS))
    args = parser.parse_args()
    if args.operation == "filter":
        print(runner_filter(args.mode))
    else:
        root = Path("app/build/outputs/androidTest-results/connected")
        verify(args.mode, root.rglob("TEST-*.xml"), Path("stream-metrics.txt").read_text())
