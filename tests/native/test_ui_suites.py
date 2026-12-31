import contextlib
import io
from pathlib import Path
import re
import unittest
from xml.etree import ElementTree as ET

import ui_suites as suites


STREAM = "rows=200 deltas=600 elapsedMs=1234 missing=0 duplicates=0 invalid=0"
SAMPLES = {
    "history": "rows=200 frames=29 p95Us=86903 droppedReports=0",
    "markdown": "codeDeltas=120 parses=10 parseUs=321 elapsedMs=500",
    "tools": "stressRows=1000 open=30 deltas=600 blocks=1470 visible=10",
    "navigation": "",
}


def check(mode, names, metrics, status=None):
    report = ET.Element("testsuite")
    for key in names:
        suite, method = key.split("#")
        case = ET.SubElement(report, "testcase", classname=f"dev.codexui.{suite}", name=method)
    if status:
        ET.SubElement(report[0], status)
    with contextlib.redirect_stdout(io.StringIO()):
        suites.verify(mode, [io.BytesIO(ET.tostring(report))], metrics)


class UiSuitesTest(unittest.TestCase):
    def test_inventory_matches_instrumentation_sources(self):
        root = Path(__file__).resolve().parents[2] / "android/app/src/androidTest/java/dev/codexui"
        # The current instrumented suites use one class per file and named @Test methods.
        methods = [f"{path.stem}#{name}" for path in root.rglob("*Test.kt")
                   for name in re.findall(r"@Test\s+(?:@[^\n]+\s+)*fun (\w+)\(", path.read_text())]
        self.assertCountEqual(methods, suites.FULL)
        self.assertEqual(len(suites.FULL), len(set(suites.FULL)))
        self.assertTrue(suites.METRICS.keys() <= set(suites.QUICK))

    def test_scope_selects_exact_cases_and_metrics(self):
        self.assertEqual(suites.FOCUS.keys(), SAMPLES.keys())
        for mode, sample in SAMPLES.items():
            with self.subTest(mode=mode):
                flag, names = suites.runner_filter(mode).split("=")
                self.assertEqual(flag, "-Pandroid.testInstrumentationRunnerArguments.class")
                cases = tuple(name.removeprefix("dev.codexui.") for name in names.split(","))
                self.assertCountEqual(cases, suites.COMMON + suites.FOCUS[mode])
                check(mode, cases, f"{STREAM}\n{sample}")
                with self.assertRaises(ValueError):
                    check(mode, cases, sample)
                if sample:
                    with self.assertRaises(ValueError):
                        check(mode, cases, STREAM)

    def test_full_and_quick_regression(self):
        metrics = "\n".join([STREAM, *SAMPLES.values()])
        for mode in ("single", "compare"):
            self.assertEqual(suites.runner_filter(mode), "")
            check(mode, suites.FULL, metrics)
            with self.assertRaises(ValueError):
                check(mode, suites.QUICK, metrics)
        self.assertEqual(suites.runner_filter("quick"),
                         "-Pandroid.testInstrumentationRunnerArguments.notClass=" +
                         ",".join(f"dev.codexui.{case}" for case in suites.PERFORMANCE))
        check("quick", suites.QUICK, metrics)
        with self.assertRaises(ValueError):
            check("quick", suites.FULL, metrics)

    def test_reject_missing_duplicate_unexpected_and_nonpassing(self):
        names = suites.selected("history")
        metrics = f"{STREAM}\n{SAMPLES['history']}"
        for wrong in (names[1:], names + names[:1], names + suites.PERFORMANCE[:1]):
            with self.assertRaises(ValueError):
                check("history", wrong, metrics)
        for status in ("skipped", "failure", "error"):
            with self.assertRaises(ValueError):
                check("history", names, metrics, status)
        with self.assertRaises(ValueError):
            check("history", names, metrics.replace("invalid=0", "invalid=1"))


if __name__ == "__main__":
    unittest.main()
