"""Check the non-debug long-chat run and report observed window frames."""

from pathlib import Path
import re
from xml.etree import ElementTree as ET


def percentile_us(samples, percentile):
    return sorted(samples)[(percentile * len(samples) - 1) // 100] // 1000


def timeline(mode, anchors, starts, update_starts, updates, idle, intended, frames, wait):
    expected = [0] * 20
    if mode == "review":
        expected[8:12] = [500] * 4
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


def summarize(reports, samples):
    cases = [case for root in reports for case in root.iter("testcase")]
    if (len(cases) != 1 or cases[0].get("classname") != "dev.codexui.LongChatBaselineTest"
            or cases[0].get("name") != "streamingWithOpenLogs"
            or any(cases[0].find(tag) is not None for tag in ("skipped", "error", "failure"))):
        raise ValueError("Expected exactly one passing long-chat test")

    header, *rounds = samples.splitlines()
    if not re.fullmatch(r"build=performance hz=[1-9]\d*(?:\.\d+)? rows=1000 logs=30 deltas=600", header):
        raise ValueError(f"Wrong long-chat target or workload: {header}")
    schedule = [(n, mode) for n in range(1, 4) for mode in ("tail", "review")]
    if len(rounds) != len(schedule):
        raise ValueError("Expected three alternating tail/review pairs")
    results = [f"D23 {header}"]
    for (n, mode), line in zip(schedule, rounds):
        match = re.fullmatch(
            rf"round={n} mode={mode} allocatedBytes=\d+ gc=\d+ maxSampledHeapBytes=[1-9]\d* "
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
        timing = timeline(mode, anchors, starts, update_starts, updates, idle, intended, frames, wait)
        slow = sum(ns > 100_000_000 for ns in frames)
        # Updates are per batch, not per frame. Stage percentiles need not
        # describe the same frame and must not be added to estimate latency.
        results.append(f"D23 {line} frames={count} p95Us={percentile_us(frames, 95)} "
                       f"p99Us={percentile_us(frames, 99)} over100ms={slow} slowPct={100 * slow / count:.2f} "
                       f"updateTotalUs={sum(updates) // 1000} updateP95Us={percentile_us(updates, 95)} "
                       f"updateMaxUs={max(updates) // 1000} waitP95Us={percentile_us(wait, 95)} "
                       f"layoutP95Us={percentile_us(layout, 95)} drawP95Us={percentile_us(draw, 95)} {timing}")
    return results


if __name__ == "__main__":
    root = Path("app/build/outputs")
    reports = (root / "androidTest-results/connected/performance").rglob("TEST-*.xml")
    sample, = (root / "connected_android_test_additional_output").rglob("long-chat.txt")
    for result in summarize([ET.parse(path) for path in reports], sample.read_text()):
        print(result)
