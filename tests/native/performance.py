"""Validate matched Android samples. Never gate speed on a shared runner."""
from pathlib import Path
from statistics import median
import sys
from xml.etree import ElementTree


def read_cases(lines, label, baseline):
    pages = ("compose", "recycler") if label == "renderer" else ("top", "history", "preview", "settings")
    expected = {(page, r, d) for page in pages
                for r in range(4) for d in (0, 600)} if label != "case" else {
        (action, r) for action in ("open", "more", "output", "hide", "close") for r in range(4)
    } | {("scroll", r, n, d) for n in (0, 10) for d in (0, 600) for r in range(4)}
    groups = {}
    for line in lines:
        fields = dict(pair.split("=") for pair in line.split())
        name = fields.pop(label)
        values = {k: int(v) for k, v in fields.items()}
        key = (name, values.pop("round"))
        if any(v < 0 for v in values.values()):
            raise ValueError(line)
        if label != "case" or name == "scroll":
            if name == "scroll":
                key += (values.pop("open"),)
            elif label == "renderer":
                if not (values["steps"] == 120 and values["frames"] >= 60
                        and values["deadlineMisses"] <= values["frames"] and values["elapsedUs"] > 0):
                    raise ValueError(line)
            else:
                if not {"root", "commits", "allocatedBytes", "gc"} <= values.keys():
                    raise ValueError(line)
            key += (values.pop("deltas"),)
            if not (values["frames"] >= 3 and 0 < values["p95Us"] <= values["p99Us"]
                    and values["over100ms"] <= values["frames"] and values["droppedReports"] >= 0):
                raise ValueError(line)
        elif values["actionToCommitUs"] <= 0:
            raise ValueError(line)
        elif not baseline and name == "output" and not 0 < values["blocks"] < 53:
            raise ValueError(line)
        expected.remove(key)
        phase = "first" if key[1] == 0 else "warm"
        groups.setdefault((phase, key[0], *key[2:]), []).append(values)
    if expected:
        raise ValueError(f"Missing samples: {sorted(expected)}")
    return groups


def read_run(root, baseline):
    surfaces, = root.rglob("surfaces.txt")
    chat, = root.rglob("chat-frames.txt")
    header, *cases = chat.read_text().splitlines()
    build, fixture = header.split(" ", 1)
    if build != ("build=debug" if baseline else "build=performance"):
        raise ValueError(f"Wrong target build: {header}")
    renderers, = root.rglob("renderers.txt")
    groups = read_cases(surfaces.read_text().splitlines(), "surface", baseline)
    groups.update(read_cases(cases, "case", baseline))
    groups.update(read_cases(renderers.read_text().splitlines(), "renderer", baseline))
    return fixture, groups


def report(label, groups):
    for group, rows in sorted(groups.items()):
        stats = {}
        for field in rows[0]:
            aggregate = sum if field in {"frames", "over100ms", "droppedReports", "gc"} else median
            stats[field] = aggregate(row[field] for row in rows)
        if "frames" in stats:
            stats["slowPct"] = round(100 * stats["over100ms"] / stats["frames"], 2)
        if "deadlineMisses" in stats:
            stats["missPct"] = round(100 * stats["deadlineMisses"] / stats["frames"], 2)
        print(label, *group, *(f"{k}={v}" for k, v in stats.items()))


def read_pairs(folder, header):
    samples = {}
    for name in ("1-baseline", "2-current", "3-current", "4-baseline"):
        path = folder / name
        expected = {"streamAcrossSurfaces", "expandedLogsAndLongChatFrameSamples", "plainTextScroll",
                    "thousandRepliesWithThirtyStreamingLogs", "longCodeStreamCoalescesWhileReadingEarlierLines"}
        for xml in (path / "connected").rglob("TEST-*.xml"):
            for case in ElementTree.parse(xml).iter("testcase"):
                if any(case.find(tag) is not None for tag in ("skipped", "failure", "error")):
                    raise ValueError(f"{name}: test did not pass: {case.get('name')}")
                expected.remove(case.get("name"))
        if expected:
            raise ValueError(f"{name}: missing tests: {sorted(expected)}")
        actual, groups = read_run(path / "connected_android_test_additional_output", name.endswith("-baseline"))
        if actual != header:
            raise ValueError(f"{name}: different display or chat fixture")
        samples[name] = groups
    return samples


if __name__ == "__main__":
    fixture, full = read_run(Path("app/build/outputs/connected_android_test_additional_output"), False)
    report("current", full)
    if sys.argv[1:] == ["compare"]:
        for label, groups in read_pairs(Path("../perf-pairs"), fixture).items():
            report(label, groups)
