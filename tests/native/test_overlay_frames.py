import io
import unittest

from overlay_frames import HEADER, PACKET, SIZE, STRIDE, check, png, read_frames, references


class OverlayFramesTest(unittest.TestCase):
    page = b"\xee" * SIZE
    editor = b"\x99" * SIZE
    popup = editor[:SIZE // 2] + b"\x66" * (SIZE // 2)
    frames = [page, editor, popup, editor, page]
    marks = [1, 2, 3, 4, 5]

    def test_rgb_stream_and_marks(self):
        raw = b"".join(HEADER + frame for frame in self.frames)
        self.assertEqual(self.frames, list(read_frames(io.BytesIO(raw))))
        self.assertTrue(png(self.editor).startswith(b"\x89PNG\r\n\x1a\n"))
        metrics = "D35 bytes=" + ",".join(str(n * PACKET) for n in self.marks)
        self.assertEqual(self.marks, references(metrics))
        for invalid in ("", metrics + "\n" + metrics, "D35 bytes=0,1,2,3,4",
                        metrics.replace(str(3 * PACKET), str(2 * PACKET))):
            with self.assertRaises(ValueError):
                references(invalid)
        for invalid in (raw[:-1], raw + HEADER[:4], b"\0" * len(HEADER) + self.page):
            with self.assertRaises(ValueError):
                list(read_frames(io.BytesIO(invalid)))

    def test_repeated_frames_and_clock_change(self):
        clock = b"\x00" * STRIDE + self.page[STRIDE:]
        steps = check([self.page, clock, self.editor, self.popup, self.editor, clock], [2, 3, 4, 5, 6])
        self.assertEqual([1, 3, 4, 5, 6], [index for _, index in steps])

    def test_rejects_partial_frames_flicker_missing_and_wrong_order(self):
        for i in range(1, 5):
            with self.assertRaises(ValueError):
                check(self.frames[:i] + [b"\xaa" * SIZE] + self.frames[i:],
                      [n + (n > i) for n in self.marks])
        with self.assertRaises(ValueError):
            check(self.frames[:2] + self.frames, [1, 2, 5, 6, 7])
        with self.assertRaises(ValueError):
            check(self.frames[:-1], self.marks)
        with self.assertRaises(ValueError):
            check(self.frames[:3] + [self.page, self.editor], self.marks)
        with self.assertRaises(ValueError):
            check([self.page] * 5, self.marks)
        with self.assertRaises(ValueError):
            check([self.editor, self.page, self.popup, self.page, self.editor], self.marks)
        with self.assertRaises(ValueError):
            check([self.page] + self.frames, self.marks)


if __name__ == "__main__":
    unittest.main()
