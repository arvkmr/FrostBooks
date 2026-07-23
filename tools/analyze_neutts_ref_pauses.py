#!/usr/bin/env python3
"""Print low-energy intervals in mono PCM16 NeuTTS speaker references."""

from __future__ import annotations

import argparse
import array
import math
import wave
from pathlib import Path


def frame_db(samples: array.array[int]) -> float:
    if not samples:
        return -120.0
    mean_square = sum(sample * sample for sample in samples) / len(samples)
    return 20.0 * math.log10(max(math.sqrt(mean_square) / 32768.0, 1e-6))


def pauses(path: Path, frame_ms: int, threshold_db: float, minimum_ms: int) -> None:
    with wave.open(str(path), "rb") as source:
        if source.getnchannels() != 1 or source.getsampwidth() != 2:
            raise ValueError(f"{path} must be mono PCM16")
        sample_rate = source.getframerate()
        pcm = array.array("h", source.readframes(source.getnframes()))
    if pcm.itemsize != 2:
        raise ValueError("This tool requires 16-bit native shorts")

    frame_samples = sample_rate * frame_ms // 1_000
    levels = [
        frame_db(pcm[offset : offset + frame_samples])
        for offset in range(0, len(pcm), frame_samples)
    ]
    minimum_frames = max(1, minimum_ms // frame_ms)
    start: int | None = None
    print(f"{path.name}: {len(pcm) / sample_rate:.3f}s")
    for index, level in enumerate(levels + [0.0]):
        if level <= threshold_db and start is None:
            start = index
        elif level > threshold_db and start is not None:
            if index - start >= minimum_frames:
                midpoint = (start + index) * frame_ms / 2_000.0
                print(
                    f"  {start * frame_ms / 1_000:.3f}-"
                    f"{index * frame_ms / 1_000:.3f}s midpoint={midpoint:.3f}s "
                    f"codec_frame={round(midpoint * 50)}"
                )
            start = None


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("wav", type=Path, nargs="+")
    parser.add_argument("--frame-ms", type=int, default=20)
    parser.add_argument("--threshold-db", type=float, default=-42.0)
    parser.add_argument("--minimum-ms", type=int, default=80)
    arguments = parser.parse_args()
    for wav in arguments.wav:
        pauses(wav, arguments.frame_ms, arguments.threshold_db, arguments.minimum_ms)


if __name__ == "__main__":
    main()
