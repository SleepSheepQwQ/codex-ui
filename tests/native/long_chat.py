"""Check the non-debug long-chat run and report observed window frames."""

from pathlib import Path
import re
from xml.etree import ElementTree as ET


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
            r"droppedReports=\d+ frameNs=([1-9]\d*(?:,[1-9]\d*){2,})", line)
        if not match:
            raise ValueError(f"Invalid long-chat round {n}: {line}")
        frames = sorted(map(int, match[1].split(",")))
        count = len(frames)
        slow = sum(ns > 100_000_000 for ns in frames)
        p95 = frames[(95 * count - 1) // 100] // 1000
        p99 = frames[(99 * count - 1) // 100] // 1000
        results.append(f"D23 {line} frames={count} p95Us={p95} p99Us={p99} "
                       f"over100ms={slow} slowPct={100 * slow / count:.2f}")
    return results


if __name__ == "__main__":
    root = Path("app/build/outputs")
    reports = (root / "androidTest-results/connected/performance").rglob("TEST-*.xml")
    sample, = (root / "connected_android_test_additional_output").rglob("long-chat.txt")
    for result in summarize([ET.parse(path) for path in reports], sample.read_text()):
        print(result)
