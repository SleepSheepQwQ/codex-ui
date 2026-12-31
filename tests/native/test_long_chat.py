import unittest
from xml.etree import ElementTree as ET

from long_chat import summarize


def report(child=""):
    return ET.fromstring('<testsuite><testcase classname="dev.codexui.LongChatBaselineTest" '
                         f'name="streamingWithOpenLogs">{child}</testcase></testsuite>')


header = "build=performance hz=59.94 rows=1000 logs=30 deltas=600"
sample = header + "".join(
    f"\nround={n} allocatedBytes=10 gc=0 maxSampledHeapBytes=20 droppedReports=1 "
    "frameNs=200000000,100000000," + ",".join(["40000000"] * 18)
    for n in range(1, 4)
)


class LongChatTest(unittest.TestCase):
    def test_nearest_rank_and_strict_slow_frame_boundary(self):
        lines = summarize([report()], sample)
        self.assertEqual(len(lines), 4)
        self.assertIn("frames=20 p95Us=100000 p99Us=200000 over100ms=1 slowPct=5.00", lines[1])

    def test_requires_the_actual_passing_test(self):
        for reports in ([], [report(), report()], [report("<skipped/>")], [report("<failure/>")],
                        [report("<error/>")], [ET.fromstring('<testcase name="other"/>')]):
            with self.assertRaises(ValueError):
                summarize(reports, sample)

    def test_rejects_wrong_workload_missing_rounds_and_invalid_frames(self):
        for old, new in (("performance", "debug"), ("59.94", "0"), ("1000 ", "200 "),
                         ("logs=30", "logs=3"), ("600", "599"), ("round=2", "round=1"),
                         ("gc=0", "gc=-1"), ("frameNs=2", "frameNs=0,2")):
            with self.subTest(field=old), self.assertRaises(ValueError):
                summarize([report()], sample.replace(old, new))
        for text in (sample.rsplit("\n", 1)[0], sample.rsplit("=", 1)[0] + "=1,2"):
            with self.assertRaises(ValueError):
                summarize([report()], text)


if __name__ == "__main__":
    unittest.main()
