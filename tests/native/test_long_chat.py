import unittest
from xml.etree import ElementTree as ET

from long_chat import summarize


def report(child=""):
    return ET.fromstring('<testsuite><testcase classname="dev.codexui.LongChatBaselineTest" '
                         f'name="streamingWithOpenLogs">{child}</testcase></testsuite>')


header = "build=performance hz=59.94 rows=1000 logs=30 deltas=600"
updates = ",".join(str(i * 1000) for i in range(20, 0, -1))
frames = "200000000,100000000," + ",".join(["40000000"] * 19)
stages = " ".join(f"{name}Ns=" + ",".join([str(ns)] * 21)
                  for name, ns in (("wait", 0), ("layout", 2000), ("draw", 3000)))
sample = header + "".join(
    f"\nround={n} allocatedBytes=10 gc=0 maxSampledHeapBytes=20 droppedReports=1 "
    f"updateNs={updates} frameNs={frames} {stages}"
    for n in range(1, 4)
)


class LongChatTest(unittest.TestCase):
    def test_nearest_rank_and_strict_slow_frame_boundary(self):
        lines = summarize([report()], sample)
        self.assertEqual(len(lines), 4)
        self.assertIn("frames=21 p95Us=100000 p99Us=200000 over100ms=1 slowPct=4.76", lines[1])
        self.assertIn("updateTotalUs=210 updateP95Us=19 updateMaxUs=20", lines[1])
        self.assertIn("waitP95Us=0 layoutP95Us=2 drawP95Us=3", lines[1])

    def test_rejects_incomplete_batches_and_unpaired_frame_samples(self):
        for old, new in (("updateNs=20000,", "updateNs="), ("updateNs=", "updateNs=1,"),
                         ("updateNs=20000", "updateNs=0"), ("waitNs=0,", "waitNs="),
                         ("layoutNs=", "layoutNs=0,"), ("drawNs=3000", "drawNs=-1")):
            with self.subTest(field=old), self.assertRaises(ValueError):
                summarize([report()], sample.replace(old, new, 1))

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
        for text in (sample.rsplit("\n", 1)[0], sample.replace(frames, "1,2")):
            with self.assertRaises(ValueError):
                summarize([report()], text)


if __name__ == "__main__":
    unittest.main()
