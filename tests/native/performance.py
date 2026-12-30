"""Validate matched Android samples. Never gate speed on a shared runner."""
from pathlib import Path
from statistics import median


def read_cases(lines, label, baseline):
    expected = {(page, r, d) for page in ("top", "history", "preview", "settings")
                for r in range(1, 4) for d in (0, 600)} if label == "surface" else {
        (action, r) for action in ("open", "more", "output", "hide", "close") for r in range(1, 4)
    } | {("scroll", r, n, d) for n in (0, 10) for d in (0, 600) for r in range(1, 4)}
    groups = {}
    for line in lines:
        fields = dict(pair.split("=") for pair in line.split())
        name = fields.pop(label)
        values = {k: int(v) for k, v in fields.items()}
        key = (name, values.pop("round"))
        if any(v < 0 for v in values.values()):
            raise ValueError(line)
        if label == "surface" or name == "scroll":
            if name == "scroll":
                key += (values.pop("open"),)
            else:
                if not {"root", "commits"} <= values.keys():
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
        groups.setdefault((key[0], *key[2:]), []).append(values)
    if expected:
        raise ValueError(f"Missing samples: {sorted(expected)}")
    return groups


def report(folder, baseline):
    root = folder / "app/build/outputs/connected_android_test_additional_output"
    surfaces, = root.rglob("surfaces.txt")
    chat, = root.rglob("chat-frames.txt")
    header, *cases = chat.read_text().splitlines()
    groups = read_cases(surfaces.read_text().splitlines(), "surface", baseline)
    groups.update(read_cases(cases, "case", baseline))
    for group, rows in sorted(groups.items()):
        stats = {}
        for field in rows[0]:
            aggregate = sum if field in {"frames", "over100ms", "droppedReports", "gc"} else median
            stats[field] = aggregate(row[field] for row in rows)
        if "frames" in stats:
            stats["slowPct"] = round(100 * stats["over100ms"] / stats["frames"], 2)
        print("baseline" if baseline else "current", *group, *(f"{k}={v}" for k, v in stats.items()))
    return header


if __name__ == "__main__":
    current = report(Path("."), False)
    baseline = Path("../perf-baseline/android")
    if baseline.is_dir() and report(baseline, True) != current:
        raise ValueError("Different build, display or chat fixture")
