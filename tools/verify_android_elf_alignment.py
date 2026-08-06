#!/usr/bin/env python3
"""Verify that packaged ARM64 ELF LOAD segments support 16 KiB pages."""

from pathlib import Path
import argparse
import struct


def verify(path: Path) -> None:
    data = path.read_bytes()
    if len(data) < 52 or data[:4] != b"\x7fELF" or data[5] != 1:
        raise ValueError(f"expected little-endian ELF: {path}")
    machine = struct.unpack_from("<H", data, 18)[0]
    if (
        data[4] == 1
        and machine == 164
        and path.name.startswith("libQnnHtpV")
        and path.name.endswith("Skel.so")
    ):
        print(f"Android page-size audit not applicable (Qualcomm DSP ELF): {path.name}")
        return
    if len(data) < 64 or data[4] != 2:
        raise ValueError(f"expected little-endian ELF64: {path}")
    if machine != 183:
        raise ValueError(f"expected ARM64 ELF: {path}")
    offset = struct.unpack_from("<Q", data, 32)[0]
    entry_size = struct.unpack_from("<H", data, 54)[0]
    entry_count = struct.unpack_from("<H", data, 56)[0]
    load_count = 0
    for index in range(entry_count):
        entry_offset = offset + index * entry_size
        entry = struct.unpack_from("<IIQQQQQQ", data, entry_offset)
        segment_type, _, file_offset, virtual_address, _, _, _, alignment = entry
        if segment_type != 1:
            continue
        load_count += 1
        if alignment < 16384:
            raise ValueError(
                f"{path}: LOAD segment {index} has {alignment}-byte alignment"
            )
        if file_offset % alignment != virtual_address % alignment:
            raise ValueError(f"{path}: LOAD segment {index} is incongruent")
    if load_count == 0:
        raise ValueError(f"no LOAD segments: {path}")
    print(f"16 KiB ELF alignment OK: {path.name}")


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("libraries", type=Path, nargs="+")
for library in parser.parse_args().libraries:
    verify(library)
