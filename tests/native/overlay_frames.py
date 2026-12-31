"""Check Android 14 screenrecord --output-format=frames on the CI Pixel 5."""

from pathlib import Path
import re
import struct
import sys
import zlib


WIDTH, HEIGHT = 360, 780
STRIDE = WIDTH * 3
SIZE = STRIDE * HEIGHT
# AOSP frameworks/av/cmds/screenrecord/FrameOutput.cpp: length excludes itself.
HEADER = struct.pack("<5I", SIZE + 16, WIDTH, HEIGHT, STRIDE, 3)
PACKET = len(HEADER) + SIZE
STATES = ("settings", "editor", "popup", "editor", "settings")


def read_frames(stream):
    while header := stream.read(len(HEADER)):
        if header != HEADER:
            raise ValueError("Invalid RGB888 screenrecord header")
        pixels = stream.read(SIZE)
        if len(pixels) != SIZE:
            raise ValueError("Truncated screenrecord frame")
        yield pixels


def png(pixels):
    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data))

    rows = b"".join(b"\0" + pixels[i:i + STRIDE] for i in range(0, SIZE, STRIDE))
    return (b"\x89PNG\r\n\x1a\n" +
            chunk(b"IHDR", struct.pack(">2I5B", WIDTH, HEIGHT, 8, 2, 0, 0, 0)) +
            chunk(b"IDAT", zlib.compress(rows, 1)) + chunk(b"IEND", b""))


def references(metrics):
    matches = re.findall(r"^D35 bytes=(\d+(?:,\d+){4})$", metrics, re.MULTILINE)
    if len(matches) != 1:
        raise ValueError("Missing or duplicate D35 capture marks")
    # The recorder may have started writing the next frame at a checkpoint.
    marks = [int(value) // PACKET for value in matches[0].split(",")]
    if marks[0] < 1 or any(a >= b for a, b in zip(marks, marks[1:])):
        raise ValueError(f"Missing recorded transition: {marks}")
    return marks


def check(frames, marks):
    if marks[-1] > len(frames):
        raise ValueError("Capture ended before the last reference")
    # Exclude system bars (clock, navigation) but keep both scrim margins.
    crop = slice(60 * STRIDE, -60 * STRIDE)
    refs = [frames[i - 1][crop] for i in marks[:3]]
    if len(set(refs)) != 3:
        raise ValueError("Settings, dialog and nested popup must be distinct")
    edge = slice(3 * 3, None, STRIDE)
    if sum(refs[0][edge]) - sum(refs[1][edge]) < 2 * (HEIGHT - 120):
        raise ValueError("Missing visible dialog scrim")
    names = dict(zip(refs, STATES[:3]))
    sequence = []
    for number, pixels in enumerate(frames, 1):
        state = names.get(pixels[crop])
        if state is None:
            raise ValueError(f"Intermediate or residual image at frame {number}")
        if not sequence or state != sequence[-1][0]:
            sequence.append((state, number))
    if tuple(name for name, _ in sequence) != STATES:
        raise ValueError(f"Unexpected window sequence: {sequence}")
    for i, (_, first) in enumerate(sequence):
        if not (marks[i - 1] if i else 0) < first <= marks[i]:
            raise ValueError(f"Window changed outside expected interval: {sequence}, {marks}")
    return sequence


def main(source, metrics, output):
    output.mkdir(parents=True, exist_ok=True)
    frames = []
    with source.open("rb") as stream:
        for pixels in read_frames(stream):
            frames.append(pixels)
            (output / f"{len(frames):04}.png").write_bytes(png(pixels))
    marks = references(metrics.read_text())
    sequence = check(frames, marks)
    summary = f"D35 frames={len(frames)} marks={marks} first={sequence}"
    print(summary)
    (output / "sequence.txt").write_text(summary + "\n")


if __name__ == "__main__":
    main(*map(Path, sys.argv[1:]))
