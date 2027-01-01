"""Validate real-frame D25 pairs separately from the Compose test-clock run."""

from pathlib import Path
import re
from xml.etree import ElementTree as ET

from long_chat import percentile_us, return_window, timeline, verify_reports


def summarize(reports, samples):
    verify_reports(reports, require_real_clock=True)
    header, *lines = samples.splitlines()
    if not re.fullmatch(r"build=performance clock=choreographer hz=[1-9]\d*(?:\.\d+)? rows=1000 logs=30 deltas=600", header):
        raise ValueError(f"Wrong real-frame target, clock or workload: {header}")
    schedule = [(pair, layout) for pair in range(1, 5)
                for layout in (("inline", "viewport") if pair % 2 else ("viewport", "inline"))]
    if len(lines) != len(schedule):
        raise ValueError("Expected four complete real-frame pairs")
    results = [f"D25Real {header}"]
    for (pair, renderer), line in zip(schedule, lines, strict=True):
        match = re.fullmatch(
            rf"pair={pair} layout={renderer} mode=review allocatedBytes=\d+ gc=\d+ maxSampledHeapBytes=[1-9]\d* "
            r"droppedReports=\d+ anchors=(\d+(?:,\d+){19}) batchStartNs=(\d+(?:,\d+){19}) "
            r"updateStartNs=(\d+(?:,\d+){19}) updateNs=([1-9]\d*(?:,[1-9]\d*){19}) "
            r"drawEndNs=(\d+(?:,\d+){19}) intendedNs=(-?\d+(?:,-?\d+)*) "
            r"frameNs=([1-9]\d*(?:,[1-9]\d*){2,}) waitNs=(\d+(?:,\d+)*) "
            r"layoutNs=(\d+(?:,\d+)*) drawNs=(\d+(?:,\d+)*)", line)
        if not match:
            raise ValueError(f"Invalid real-frame pair {pair} ({renderer}): {line}")
        anchors, starts, update_starts, updates, drawn, intended, frames, wait, layout, draw = (
            list(map(int, part.split(","))) for part in match.groups())
        if not (len(frames) == len(intended) == len(wait) == len(layout) == len(draw)):
            raise ValueError(f"Mismatched real-frame stages in pair {pair}")
        timing = timeline("review", anchors, starts, update_starts, updates, drawn, intended, frames, wait,
                          review_index=530 if renderer == "viewport" else 500)
        index, left, right = return_window(starts, drawn, intended, wait)
        frame = index + 1 if right > left else "-"
        requests = [end - start for start, end in zip(starts, drawn, strict=True)]
        slow = sum(ns > 100_000_000 for ns in frames)
        results.append(
            f"D25Real {line} frames={len(frames)} p95Us={percentile_us(frames, 95)} "
            f"p99Us={percentile_us(frames, 99)} over100ms={slow} slowPct={100 * slow / len(frames):.2f} "
            f"updateTotalUs={sum(updates) // 1000} updateP95Us={percentile_us(updates, 95)} "
            f"requestDrawP95Us={percentile_us(requests, 95)} returnDrawUs={requests[12] // 1000} "
            f"returnFrame={frame} returnWaitOverlapNs={max(0, right - left)} {timing}")
    return results


if __name__ == "__main__":
    root = Path("app/build/outputs")
    reports = (root / "androidTest-results/connected/performance").rglob("TEST-*.xml")
    sample, = (root / "connected_android_test_additional_output").rglob("real-clock.txt")
    for result in summarize([ET.parse(path) for path in reports], sample.read_text()):
        print(result)
