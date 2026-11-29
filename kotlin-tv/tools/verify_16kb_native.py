#!/usr/bin/env python3
"""Verify 16 KB ELF segment alignment for arm64 shared libraries packaged in APKs."""

from __future__ import annotations

import struct
import sys
import zipfile
from pathlib import Path

PAGE_SIZE = 16 * 1024


def verify_elf(name: str, data: bytes) -> list[str]:
    errors: list[str] = []
    if len(data) < 64 or data[:4] != b"\x7fELF":
        return [f"{name}: not a valid ELF64 shared library"]
    if data[4] != 2:
        return [f"{name}: arm64 library is not ELF64"]
    if data[5] != 1:
        return [f"{name}: unsupported non-little-endian ELF"]
    phoff = struct.unpack_from("<Q", data, 32)[0]
    phentsize = struct.unpack_from("<H", data, 54)[0]
    phnum = struct.unpack_from("<H", data, 56)[0]
    if phentsize < 56 or phoff + phentsize * phnum > len(data):
        return [f"{name}: invalid ELF program-header table"]

    loads = 0
    for index in range(phnum):
        offset = phoff + index * phentsize
        p_type, _flags, p_offset, p_vaddr, _paddr, _filesz, _memsz, p_align = (
            struct.unpack_from("<IIQQQQQQ", data, offset)
        )
        if p_type != 1:  # PT_LOAD
            continue
        loads += 1
        if p_align < PAGE_SIZE:
            errors.append(
                f"{name}: PT_LOAD[{index}] p_align=0x{p_align:x}, expected >=0x{PAGE_SIZE:x}"
            )
        if (p_vaddr - p_offset) % PAGE_SIZE != 0:
            errors.append(
                f"{name}: PT_LOAD[{index}] p_vaddr/p_offset are not congruent modulo 16 KB"
            )
    if loads == 0:
        errors.append(f"{name}: ELF has no PT_LOAD segments")
    return errors


def verify_apk(apk: Path) -> list[str]:
    errors: list[str] = []
    try:
        with zipfile.ZipFile(apk) as archive:
            names = [
                name for name in archive.namelist()
                if name.startswith("lib/arm64-v8a/") and name.endswith(".so")
            ]
            if not names:
                return [f"{apk}: no arm64-v8a shared libraries found"]
            if not any(name.endswith("/libgojni.so") for name in names):
                errors.append(f"{apk}: openhongguo libgojni.so is missing from arm64-v8a")
            for name in names:
                errors.extend(verify_elf(f"{apk}!/{name}", archive.read(name)))
    except (OSError, zipfile.BadZipFile) as problem:
        errors.append(f"{apk}: cannot inspect APK: {problem}")
    return errors


def main() -> int:
    if len(sys.argv) < 2:
        print("usage: verify_16kb_native.py APK [APK ...]", file=sys.stderr)
        return 2
    errors: list[str] = []
    for value in sys.argv[1:]:
        apk = Path(value)
        if not apk.is_file():
            errors.append(f"{apk}: APK does not exist")
        else:
            errors.extend(verify_apk(apk))
    if errors:
        print("\n".join(errors), file=sys.stderr)
        return 1
    print("All arm64 native libraries use 16 KB-compatible ELF LOAD alignment.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
