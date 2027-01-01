import unittest
from xml.etree import ElementTree as ET

from long_chat import summarize, timeline, trace_summary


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
trace_line = sample.splitlines()[2].replace("round=1", "trace=1").replace(
    "waitNs=" + csv([0] * 21), "waitNs=" + csv([0] * 13 + [40_000_000] + [0] * 7))
trace = trace_line + (
    "\nstack=1150000000,1150000010 android.os.MessageQueue.nativePollOnce"
    "\nstack=1199999999,1200000001 ConversationRowsKt.conversationRows"
    "\nstack=1200000002,1200000003 -"
    "\nstack=1201000000,1202000000 ConversationKt$ActivityDetail$1.invoke;ConversationKt.ActivityDetail;"
    "LazyListMeasureKt.measureLazyList;AndroidComposeView.measureAndLayoutForTest"
    "\nstack=1205000000,1206000000 androidx.compose.ui.text.Paragraph.layout"
    "\nstack=1209000000,1210000000 CompositionImpl.recompose"
    "\nstack=1210000000,1210000001 ConversationRowsKt.conversationRows"
)
traced = sample + "".join("\n" + trace.replace("trace=1", f"trace={n}") for n in range(1, 4))
viewport = csv([0] * 8 + [530] * 4 + [0] * 8)
pairs = []
for number, order in enumerate([("inline", "viewport"), ("viewport", "inline")] * 2, 1):
    for layout in order:
        line = trace_line.replace("trace=1", f"pair={number} layout={layout}")
        if layout == "viewport":
            line = line.replace(anchors["review"], viewport)
        pairs.append(line)
paired = traced.replace("\ntrace=1", "\n" + "\n".join(pairs) + "\ntrace=1")


class LongChatTest(unittest.TestCase):
    def test_layout_pairs_match_the_same_reply_and_keep_d23_separate(self):
        lines = summarize([report()], paired, require_traces=True, require_pairs=True)
        self.assertEqual(lines[:7] + lines[15:], summarize([report()], traced))
        self.assertEqual(len(lines), 18)
        for result, raw in zip(lines[7:15], pairs, strict=True):
            self.assertTrue(result.startswith("D25 " + raw + " "))
            self.assertIn("worstFrame=1 ", result)
            self.assertIn("returnBatchUs=80000 returnFrame=14 returnWaitOverlapNs=10000000", result)
        no_wait = paired.replace(pairs[0], sample.splitlines()[2].replace("round=1", "pair=1 layout=inline"))
        self.assertIn("returnFrame=- returnWaitOverlapNs=0", summarize([report()], no_wait)[7])

    def test_ci_rejects_wrong_pair_order_layout_or_physical_anchor(self):
        for bad in (traced, paired.replace(pairs[0] + "\n", ""), paired + "\n" + pairs[0],
                    paired.replace("\n".join(pairs[:2]), "\n".join(pairs[1::-1])),
                    paired.replace(pairs[0], pairs[1]), paired.replace("pair=2", "pair=1"),
                    paired.replace("layout=viewport", "layout=other", 1),
                    paired.replace("layout=inline mode=review", "layout=inline mode=tail", 1),
                    paired.replace(viewport, anchors["review"], 1),
                    paired.replace(pairs[0], pairs[0].replace(anchors["review"], viewport)),
                    paired.replace(pairs[1], pairs[1] + "\nstack=1200000000,1200000001 x.y"),
                    paired.split("\ntrace=")[0]):
            with self.subTest(length=len(bad)), self.assertRaises(ValueError):
                summarize([report()], bad, require_traces=True, require_pairs=True)

    def test_replays_do_not_contaminate_baseline_or_count_ambiguous_stacks(self):
        lines = summarize([report()], traced, require_traces=True)
        self.assertEqual(lines[:7], summarize([report()], sample))
        self.assertEqual(len(lines), 10)
        # Frame 14 waits from 1170 to 1210 ms. Batch 13 starts at 1200 ms.
        self.assertEqual(lines[7], "D23Trace round=1 batch=13 frame=14 waitOverlapNs=10000000 "
                         "captured=6 inWait=2 uncertain=3 rows=0 recompose=0 lazy=1 "
                         "detail=1 text=1 testClock=1 poll=0")

    def test_return_can_miss_all_frames_or_intersect_several_waits(self):
        stacks = ["stack=1210000000,1210001000 android.os.MessageQueue.nativePollOnce"]
        idle = [t + 80_000_000 for t in starts]
        no_wait = trace_summary(1, stacks, starts, idle, [0, 1_200_000_000], [1, 0])
        self.assertIn("frame=- waitOverlapNs=0 captured=1 inWait=0 uncertain=0", no_wait)
        result = trace_summary(1, stacks, starts, idle, [1_100_000_000, 1_209_000_000],
                               [101_000_000, 10_000_000])
        self.assertIn("frame=2 waitOverlapNs=10000000 captured=1 inWait=1", result)
        self.assertIn("poll=1", result)

    def test_ci_requires_complete_ordered_review_traces_and_usable_samples(self):
        for bad in (sample, traced.rsplit("\ntrace=", 1)[0], traced + "\n" + trace,
                    traced.replace("trace=2", "trace=3"), traced.replace("trace=1 mode=review", "trace=1 mode=tail"),
                    traced.replace(trace, trace_line), traced.replace("1150000010", "1150001000oops"),
                    traced.replace("1150000010", "1149999999"), traced.replace("1150000010", "1200000000"),
                    traced.replace(trace, trace_line + "\nstack=1200000000,1200001000 -"),
                    traced.replace(trace, trace_line + "\nstack=900000000,900000010 x.y"),
                    traced.replace(trace, trace_line + "\nstack=1200000000,1200000000 x.y" * 513)):
            with self.subTest(length=len(bad)), self.assertRaises(ValueError):
                summarize([report()], bad, require_traces=True)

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
