"""Check the non-debug long-chat run and report observed window frames."""

from pathlib import Path
import re
from xml.etree import ElementTree as ET


def percentile_us(samples, percentile):
    return sorted(samples)[(percentile * len(samples) - 1) // 100] // 1000


def summarize(reports, samples):
    cases = [case for root in reports for case in root.iter("testcase")]
    if (len(cases) != 1 or cases[0].get("classname") != "dev.codexui.LongChatBaselineTest"
            or cases[0].get("name") != "streamingWithOpenLogs"
            or any(cases[0].find(tag) is not None for tag in ("skipped", "error", "failure"))):
        raise ValueError("Expected exactly one passing long-chat test")

    header, *rounds = samples.splitlines()
    if not re.fullmatch(r"build=performance hz=[1-9]\d*(?:\.\d+)? rows=1000 logs=30 deltas=600", header):
        raise ValueError(f"Wrong long-chat target or workload: {header}")
    if len(rounds) != 3:
        raise ValueError("Expected three rounds")
    results = [f"D23 {header}"]
    for n, line in enumerate(rounds, 1):
        match = re.fullmatch(
            rf"round={n} allocatedBytes=\d+ gc=\d+ maxSampledHeapBytes=[1-9]\d* "
            r"droppedReports=\d+ updateNs=([1-9]\d*(?:,[1-9]\d*){19}) "
            r"frameNs=([1-9]\d*(?:,[1-9]\d*){2,}) waitNs=(\d+(?:,\d+)*) "
            r"layoutNs=(\d+(?:,\d+)*) drawNs=(\d+(?:,\d+)*)", line)
        if not match:
            raise ValueError(f"Invalid long-chat round {n}: {line}")
        updates, frames, wait, layout, draw = (list(map(int, part.split(","))) for part in match.groups())
        count = len(frames)
        if not (len(wait) == len(layout) == len(draw) == count):
            raise ValueError(f"Mismatched frame stages in round {n}")
        slow = sum(ns > 100_000_000 for ns in frames)
        # Updates are per batch, not per frame. Stage percentiles need not
        # describe the same frame and must not be added to estimate latency.
        results.append(f"D23 {line} frames={count} p95Us={percentile_us(frames, 95)} "
                       f"p99Us={percentile_us(frames, 99)} over100ms={slow} slowPct={100 * slow / count:.2f} "
                       f"updateTotalUs={sum(updates) // 1000} updateP95Us={percentile_us(updates, 95)} "
                       f"updateMaxUs={max(updates) // 1000} waitP95Us={percentile_us(wait, 95)} "
                       f"layoutP95Us={percentile_us(layout, 95)} drawP95Us={percentile_us(draw, 95)}")
    return results


if __name__ == "__main__":
    root = Path("app/build/outputs")
    reports = (root / "androidTest-results/connected/performance").rglob("TEST-*.xml")
    sample, = (root / "connected_android_test_additional_output").rglob("long-chat.txt")
    for result in summarize([ET.parse(path) for path in reports], sample.read_text()):
        print(result)
