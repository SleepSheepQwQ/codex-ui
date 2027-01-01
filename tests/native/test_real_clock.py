import unittest
from xml.etree import ElementTree as ET

from long_chat import summarize as baseline
from real_clock import summarize
from test_long_chat import header as clock_header, paired, pairs, report


def reports(child=""):
    return [report(), ET.fromstring('<testsuite><testcase classname="dev.codexui.LongChatRealClockTest" '
                                   f'name="streamingWithRealFrames">{child}</testcase></testsuite>')]


header = "build=performance clock=choreographer hz=59.94 rows=1000 logs=30 deltas=600"
sample = header + "\n" + "\n".join(pairs).replace("idleNs=", "drawEndNs=")


class RealClockTest(unittest.TestCase):
    def test_paired_draw_timestamps_stay_separate_from_test_clock(self):
        lines = summarize(reports(), sample)
        self.assertEqual(len(lines), 9)
        self.assertEqual(lines[0], "D25Real " + header)
        for line in lines[1:]:
            self.assertTrue(line.startswith("D25Real pair="))
            self.assertIn("frames=21 p95Us=100000 p99Us=200000 over100ms=1 slowPct=4.76", line)
            self.assertIn("requestDrawP95Us=80000 returnDrawUs=80000", line)
            self.assertIn("returnFrame=14 returnWaitOverlapNs=10000000", line)
        # The two reports must pass, but clock-driven baselines stay unchanged.
        self.assertEqual(baseline([report()], paired), baseline(reports(), paired, require_real_clock=True))
        with self.assertRaises(ValueError):
            baseline(reports(), paired)

    def test_rejects_clock_workload_missing_replays_and_traces(self):
        for bad in (sample.replace(header, clock_header), sample.replace("choreographer", "test"),
                    sample.replace("performance", "debug"), sample.replace("hz=59.94", "hz=0"),
                    sample.replace("logs=30", "logs=29"), sample.replace("deltas=600", "deltas=599"),
                    sample.rsplit("\n", 1)[0], sample + "\n" + sample.splitlines()[-1],
                    sample + "\nstack=0,1 x.y", sample.replace("pair=2", "pair=1"),
                    sample.replace("mode=review", "mode=tail", 1)):
            with self.subTest(length=len(bad)), self.assertRaises(ValueError):
                summarize(reports(), bad)

    def test_rejects_wrong_order_layout_anchor_or_frame_alignment(self):
        lines = sample.splitlines()
        for bad in ("\n".join([lines[0], lines[2], lines[1], *lines[3:]]),
                    sample.replace("layout=viewport", "layout=inline", 1),
                    sample.replace("530,530,530,530", "500,500,500,500", 1),
                    sample.replace("drawEndNs=80000000,", "drawEndNs=100000001,", 1),
                    sample.replace("updateStartNs=1000,", "updateStartNs=80000000,", 1),
                    sample.replace("layoutNs=2000,", "layoutNs=", 1),
                    sample.replace("waitNs=0,", "waitNs=200000001,", 1),
                    sample.replace("intendedNs=0,", "intendedNs=-1,", 1)):
            with self.subTest(length=len(bad)), self.assertRaises(ValueError):
                summarize(reports(), bad)

    def test_requires_both_actual_tests_without_duplicates_failures_or_skips(self):
        for bad in ([], [report()], reports() + [report()], reports("<skipped/>"),
                    reports("<error/>"), reports("<failure/>"),
                    [reports()[1]], [report("<failure/>"), reports()[1]]):
            with self.assertRaises(ValueError):
                summarize(bad, sample)
            with self.assertRaises(ValueError):
                baseline(bad, paired, require_real_clock=True)


if __name__ == "__main__":
    unittest.main()
