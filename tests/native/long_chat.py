"""Check the non-debug long-chat run and report observed window frames."""

from pathlib import Path
import re
from xml.etree import ElementTree as ET


def percentile_us(samples, percentile):
    return sorted(samples)[(percentile * len(samples) - 1) // 100] // 1000


def timeline(mode, anchors, starts, update_starts, updates, idle, intended, frames, wait, *, review_index=500):
    expected = [0] * 20
    if mode == "review":
        expected[8:12] = [review_index] * 4
    if anchors != expected:
        raise ValueError(f"Unexpected {mode} reading positions: {anchors}")
    if starts[0] != 0 or any(end > start for end, start in zip(idle, starts[1:])):
        raise ValueError("Batch windows must start at zero and not overlap")
    for start, update, elapsed, end in zip(starts, update_starts, updates, idle, strict=True):
        if not start <= update < update + elapsed <= end:
            raise ValueError("Update outside its batch window")

    # A frame can overlap zero or several batches, and a batch need not draw.
    # Intersect half-open intervals; overlap alone never establishes causality.
    batches, wait_update_us = [], []
    previous_input = -1
    for vsync, duration, delay in zip(intended, frames, wait, strict=True):
        input_start = vsync + delay
        if not previous_input < input_start < idle[-1] or delay > duration:
            raise ValueError("Invalid frame timeline or sample outside the run")
        previous_input = input_start
        batches.append("+".join(str(i) for i, (start, end) in enumerate(zip(starts, idle), 1)
                                if vsync < end and start < vsync + duration) or "-")
        overlap = sum(max(0, min(input_start, start + elapsed) - max(vsync, start))
                      for start, elapsed in zip(update_starts, updates))
        wait_update_us.append(str(overlap // 1000))
    worst = frames.index(max(frames))
    return (f"worstFrame={worst + 1} worstUs={frames[worst] // 1000} worstWaitUs={wait[worst] // 1000} "
            f"frameBatches={','.join(batches)} waitUpdateUs={','.join(wait_update_us)}")


# A stack can contain several of these at once: the test clock can drive
# remeasurement, which in turn may compose a tool row and lay out its text.
STACK_MARKERS = {
    "rows": ("ConversationRowsKt.conversationRows",),
    "recompose": ("Recomposer.performRecompose", "CompositionImpl.recompose"),
    "lazy": ("LazyListMeasureKt.measureLazyList", "LazyLayoutMeasureScopeImpl.measure"),
    "detail": ("ConversationKt.ActivityDetail", "ConversationKt$ActivityDetail"),
    "text": ("ParagraphLayoutCache.", "android.text.StaticLayout.", "androidx.compose.ui.text."),
    "testClock": ("AbstractMainTestClock.", ".measureAndLayoutForTest"),
    "poll": ("android.os.MessageQueue.nativePollOnce",),
}


def return_window(starts, idle, intended, wait):
    # Select by overlap with the return, not by frame number or the overall
    # slowest frame. A wait may span only part of the batch, or miss it.
    windows = [(max(t, starts[12]), min(t + delay, idle[12]))
               for t, delay in zip(intended, wait, strict=True)]
    index = max(range(len(windows)), key=lambda i: windows[i][1] - windows[i][0])
    return index, *windows[index]


def trace_summary(n, stack_lines, starts, idle, intended, wait):
    index, left, right = return_window(starts, idle, intended, wait)
    counts = dict.fromkeys(STACK_MARKERS, 0)
    previous = idle[10]
    captured = inside = uncertain = 0
    if not 1 <= len(stack_lines) <= 512:
        raise ValueError(f"Missing or excessive stack samples in trace {n}")
    for line in stack_lines:
        match = re.fullmatch(r"stack=(\d+),(\d+) (.+)", line)
        if not match:
            raise ValueError(f"Malformed stack sample in trace {n}")
        start, end = map(int, match.group(1, 2))
        stack = match.group(3)
        if not previous <= start <= end:
            raise ValueError(f"Unordered stack capture in trace {n}")
        previous = end
        if stack != "-" and starts[11] <= start <= end < idle[13]:
            captured += 1
        if right <= left or start >= right or end < left:
            continue
        if start < left or end >= right or stack == "-":
            uncertain += 1
            continue
        inside += 1
        for name, markers in STACK_MARKERS.items():
            if any(marker in stack for marker in markers):
                counts[name] += 1
    if not captured:
        raise ValueError(f"No main thread stacks during batches 12–14 in trace {n}")
    hits = " ".join(f"{name}={value}" for name, value in counts.items())
    frame = index + 1 if right > left else "-"
    return (f"D23Trace round={n} batch=13 frame={frame} waitOverlapNs={max(0, right - left)} "
            f"captured={captured} inWait={inside} uncertain={uncertain} {hits}")


def verify_reports(reports, *, require_real_clock=False):
    cases = [case for root in reports for case in root.iter("testcase")]
    expected = [("dev.codexui.LongChatBaselineTest", "streamingWithOpenLogs")]
    if require_real_clock:
        expected.append(("dev.codexui.LongChatRealClockTest", "streamingWithRealFrames"))
    actual = [(case.get("classname"), case.get("name")) for case in cases]
    if (len(actual) != len(expected) or set(actual) != set(expected)
            or any(case.find(tag) is not None for case in cases for tag in ("skipped", "error", "failure"))):
        raise ValueError(f"Expected exactly these passing long-chat tests: {expected}")


def summarize(reports, samples, *, require_traces=False, require_pairs=False, require_real_clock=False):
    verify_reports(reports, require_real_clock=require_real_clock)

    header, *lines = samples.splitlines()
    if not re.fullmatch(r"build=performance hz=[1-9]\d*(?:\.\d+)? rows=1000 logs=30 deltas=600", header):
        raise ValueError(f"Wrong long-chat target or workload: {header}")
    rounds = []
    for line in lines:
        if line.startswith("stack=") and rounds and rounds[-1][0].startswith("trace="):
            rounds[-1][1].append(line)
        else:
            rounds.append((line, []))
    schedule = [("round", n, mode, "") for n in range(1, 4) for mode in ("tail", "review")]
    # Archived D23 reports have neither pairs nor (in earlier runs) traces.
    if require_pairs or any(line.startswith("pair=") for line, _ in rounds):
        for n in range(1, 5):
            layouts = ("inline", "viewport") if n % 2 else ("viewport", "inline")
            schedule.extend(("pair", n, "review", layout) for layout in layouts)
    if require_traces or len(rounds) > len(schedule):
        schedule.extend(("trace", n, "review", "") for n in range(1, 4))
    if len(rounds) != len(schedule):
        raise ValueError("Incomplete baseline pairs or diagnostic replays")
    results = [f"D23 {header}"]
    for (kind, n, mode, renderer), (line, stacks) in zip(schedule, rounds, strict=True):
        variant = f" layout={renderer}" if renderer else ""
        match = re.fullmatch(
            rf"{kind}={n}{variant} mode={mode} allocatedBytes=\d+ gc=\d+ maxSampledHeapBytes=[1-9]\d* "
            r"droppedReports=\d+ anchors=(\d+(?:,\d+){19}) batchStartNs=(\d+(?:,\d+){19}) "
            r"updateStartNs=(\d+(?:,\d+){19}) updateNs=([1-9]\d*(?:,[1-9]\d*){19}) "
            r"idleNs=(\d+(?:,\d+){19}) intendedNs=(-?\d+(?:,-?\d+)*) "
            r"frameNs=([1-9]\d*(?:,[1-9]\d*){2,}) waitNs=(\d+(?:,\d+)*) "
            r"layoutNs=(\d+(?:,\d+)*) drawNs=(\d+(?:,\d+)*)", line)
        if not match:
            raise ValueError(f"Invalid long-chat round {n} ({mode}): {line}")
        anchors, starts, update_starts, updates, idle, intended, frames, wait, layout, draw = (
            list(map(int, part.split(","))) for part in match.groups())
        count = len(frames)
        if not (len(intended) == len(wait) == len(layout) == len(draw) == count):
            raise ValueError(f"Mismatched frame stages in round {n}")
        timing = timeline(mode, anchors, starts, update_starts, updates, idle, intended, frames, wait,
                          review_index=530 if renderer == "viewport" else 500)
        if kind == "trace":
            results.append(trace_summary(n, stacks, starts, idle, intended, wait))
            continue
        slow = sum(ns > 100_000_000 for ns in frames)
        tag = "D23"
        if kind == "pair":
            tag = "D25"
            index, left, right = return_window(starts, idle, intended, wait)
            frame = index + 1 if right > left else "-"
            timing += (f" returnBatchUs={(idle[12] - starts[12]) // 1000} returnFrame={frame}"
                       f" returnWaitOverlapNs={max(0, right - left)}")
        # Updates are per batch, not per frame. Stage percentiles need not
        # describe the same frame and must not be added to estimate latency.
        results.append(f"{tag} {line} frames={count} p95Us={percentile_us(frames, 95)} "
                       f"p99Us={percentile_us(frames, 99)} over100ms={slow} slowPct={100 * slow / count:.2f} "
                       f"updateTotalUs={sum(updates) // 1000} updateP95Us={percentile_us(updates, 95)} "
                       f"updateMaxUs={max(updates) // 1000} waitP95Us={percentile_us(wait, 95)} "
                       f"layoutP95Us={percentile_us(layout, 95)} drawP95Us={percentile_us(draw, 95)} {timing}")
    return results


if __name__ == "__main__":
    root = Path("app/build/outputs")
    reports = (root / "androidTest-results/connected/performance").rglob("TEST-*.xml")
    sample, = (root / "connected_android_test_additional_output").rglob("long-chat.txt")
    for result in summarize([ET.parse(path) for path in reports], sample.read_text(),
                            require_traces=True, require_pairs=True, require_real_clock=True):
        print(result)
