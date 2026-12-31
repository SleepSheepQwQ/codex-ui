import unittest
from xml.etree import ElementTree as ET

from long_chat import summarize, timeline


def report(child=""):
    return ET.fromstring('<testsuite><testcase classname="dev.codexui.LongChatBaselineTest" '
                         f'name="streamingWithOpenLogs">{child}</testcase></testsuite>')


def csv(values):
    return ",".join(map(str, values))


header = "build=performance hz=59.94 rows=1000 logs=30 deltas=600"
anchors = {"tail": csv([0] * 20), "review": csv([0] * 8 + [500] * 4 + [0] * 8)}
starts = range(0, 2_000_000_000, 100_000_000)
updates = ",".join(str(i * 1000) for i in range(20, 0, -1))
intended = csv(range(0, 1_890_000_000, 90_000_000))
frames = "200000000,100000000," + ",".join(["40000000"] * 19)
stages = " ".join(f"{name}Ns=" + ",".join([str(ns)] * 21)
                  for name, ns in (("wait", 0), ("layout", 2000), ("draw", 3000)))
sample = header + "".join(
    f"\nround={n} mode={mode} allocatedBytes=10 gc=0 maxSampledHeapBytes=20 droppedReports=1 "
    f"anchors={anchors[mode]} batchStartNs={csv(starts)} updateStartNs={csv(t + 1000 for t in starts)} "
    f"updateNs={updates} idleNs={csv(t + 80_000_000 for t in starts)} "
    f"intendedNs={intended} frameNs={frames} {stages}"
    for n in range(1, 4) for mode in ("tail", "review")
)


class LongChatTest(unittest.TestCase):
    def test_nearest_rank_and_strict_slow_frame_boundary(self):
        lines = summarize([report()], sample)
        self.assertEqual(len(lines), 7)
        self.assertIn("frames=21 p95Us=100000 p99Us=200000 over100ms=1 slowPct=4.76", lines[1])
        self.assertIn("updateTotalUs=210 updateP95Us=19 updateMaxUs=20", lines[1])
        self.assertIn("waitP95Us=0 layoutP95Us=2 drawP95Us=3", lines[1])
        self.assertIn("worstFrame=1 worstUs=200000 worstWaitUs=0 frameBatches=1+2,2,", lines[1])

    def test_frame_and_wait_overlaps_use_timestamps_not_report_numbers(self):
        # First frame starts before sampling. Second fits exactly between batches.
        # Third spans two updates, only part of the latter is inside the wait.
        result = timeline("tail", [0] * 20, starts, [t + 1000 for t in starts], [20_000] * 20,
                          [t + 80_000_000 for t in starts],
                          [-5000, 80_000_000, 800_001_000], [30_000, 20_000_000, 120_000_000],
                          [10_000, 0, 100_005_000])
        self.assertEqual(result, "worstFrame=3 worstUs=120000 worstWaitUs=100005 "
                                 "frameBatches=1,-,9+10 waitUpdateUs=4,0,25")

    def test_rejects_wrong_order_and_wrong_reading_positions(self):
        for old, new in (("mode=tail", "mode=review"), ("mode=review", "mode=tail"),
                         (anchors["review"], anchors["tail"]), (anchors["tail"], anchors["review"])):
            with self.subTest(field=old), self.assertRaises(ValueError):
                summarize([report()], sample.replace(old, new, 1))

    def test_rejects_misaligned_timestamps_and_out_of_window_frames(self):
        for old, new in (("batchStartNs=0", "batchStartNs=1"), ("batchStartNs=0,", "batchStartNs="),
                         ("updateStartNs=1000,", "updateStartNs=80000000,"),
                         ("idleNs=80000000,", "idleNs=100000001,"),
                         ("intendedNs=0,", "intendedNs="), ("intendedNs=0,", "intendedNs=-1,"),
                         ("intendedNs=0,90000000,", "intendedNs=0,0,"),
                         ("1800000000 frameNs", "1980000000 frameNs"),
                         ("waitNs=0,", "waitNs=200000001,")):
            with self.subTest(field=new), self.assertRaises(ValueError):
                summarize([report()], sample.replace(old, new, 1))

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
        for text in (sample.rsplit("\n", 1)[0], sample.replace(frames, "1,2"), sample + "\n" + sample):
            with self.assertRaises(ValueError):
                summarize([report()], text)


if __name__ == "__main__":
    unittest.main()
