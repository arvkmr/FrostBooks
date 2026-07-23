#!/usr/bin/env python3
"""Convert NeuTTS-2E's tiny PyTorch reference tensors without importing PyTorch.

The upstream files are uncompressed PyTorch ZIP archives containing one contiguous
CPU IntStorage. The storage payload is already little-endian int32, which is the
runtime format consumed by the Android engine.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import zipfile
from pathlib import Path


SOURCE_COMMIT = "ac69851f28fc63a487917e7c2e27f0d75c759cba"
SPEAKERS = ("emily", "paul", "sophie", "steven")
SHORT_REFERENCES = {
    # Cut points are the ends of low-energy intervals measured in the pinned WAVs.
    # NeuCodec emits 50 frames/second, so these preserve transcript/audio boundaries.
    "emily": (
        "helping us to develop the scope of work for a future procurement.",
        54,
        207,
        "pause-end-to-pause-start",
    ),
    "paul": (
        "Halloween came from the ancient Celtic festival Soin.",
        0,
        148,
        "start-to-pause",
    ),
    "sophie": (
        "Last. So we just need to make the rest of the connection.",
        0,
        175,
        "full-reference",
    ),
    "steven": (
        "Meaning that my relationship with the other factions has been getting better,",
        0,
        174,
        "start-to-pause",
    ),
}


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def convert(source: Path, output: Path) -> None:
    output.mkdir(parents=True, exist_ok=True)
    entries: list[dict[str, object]] = []

    for speaker in SPEAKERS:
        pt_path = source / f"{speaker}.pt"
        transcript = (source / f"{speaker}.txt").read_text(encoding="utf-8").strip()
        pt_bytes = pt_path.read_bytes()
        with zipfile.ZipFile(pt_path) as archive:
            names = archive.namelist()
            storage_names = [name for name in names if name.endswith("/data/0")]
            if len(storage_names) != 1:
                raise ValueError(f"{pt_path} does not contain one storage payload")
            pickle_name = next(name for name in names if name.endswith("/data.pkl"))
            metadata = archive.read(pickle_name)
            if b"IntStorage" not in metadata or b"_rebuild_tensor_v2" not in metadata:
                raise ValueError(f"{pt_path} is not the expected contiguous int32 tensor")
            byteorder_names = [name for name in names if name.endswith("/byteorder")]
            if byteorder_names and archive.read(byteorder_names[0]).strip() != b"little":
                raise ValueError(f"{pt_path} is not little-endian")
            raw = archive.read(storage_names[0])

        if not raw or len(raw) % 4:
            raise ValueError(f"{pt_path} storage is not an int32 array")
        output_name = f"{speaker}.bin"
        (output / output_name).write_bytes(raw)
        short_transcript, short_start, short_end, short_boundary = SHORT_REFERENCES[speaker]
        full_count = len(raw) // 4
        if not 0 <= short_start < short_end <= full_count:
            raise ValueError(f"{speaker} short reference range is invalid")
        short_count = short_end - short_start
        short_raw = raw[short_start * 4 : short_end * 4]
        short_output_name = output_name if short_count == full_count else f"{speaker}_short.bin"
        if short_output_name != output_name:
            (output / short_output_name).write_bytes(short_raw)
        entries.append(
            {
                "id": speaker,
                "file": output_name,
                "transcript": transcript,
                "codeCount": full_count,
                "sha256": sha256(raw),
                "sourcePtSha256": sha256(pt_bytes),
                "short": {
                    "file": short_output_name,
                    "transcript": short_transcript,
                    "codeCount": short_count,
                    "sha256": sha256(short_raw),
                    "sourceRange": [short_start, short_end],
                    "boundary": short_boundary,
                },
            }
        )

    manifest = {
        "format": "int32-le-v1",
        "sourceRepository": "https://github.com/neuphonic/neutts",
        "sourceCommit": SOURCE_COMMIT,
        "speakers": entries,
    }
    (output / "manifest.json").write_text(
        json.dumps(manifest, indent=2, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("source", type=Path, help="Directory containing speaker .pt/.txt files")
    parser.add_argument("output", type=Path, help="Android asset output directory")
    args = parser.parse_args()
    convert(args.source, args.output)


if __name__ == "__main__":
    main()
