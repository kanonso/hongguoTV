#!/usr/bin/env python3
"""Verify 16 KB ELF LOAD alignment for ARM32 and ARM64 native libraries in APKs."""

from __future__ import annotations

import struct
import sys
import zipfile
from pathlib import Path

PAGE_SIZE = 16 * 1024
ANDROID_ABIS = {
    "armeabi-v7a": 1,  # ELFCLASS32
    "arm64-v8a": 2,    # ELFCLASS64
}


def verify_elf(name: str, data: bytes, expected_class: int) -> list[str]:
    errors: list[str] = []
    if len(data) < 16 or data[:4] != b"\x7fELF":
        return [f"{name}: not a valid ELF shared library"]
    elf_class = data[4]
    if elf_class != expected_class:
        expected = "ELF32" if expected_class == 1 else "ELF64"
        return [f"{name}: expected {expected}, found ELF class {elf_class}"]
    if data[5] != 1:
        return [f"{name}: unsupported non-little-endian ELF"]

    if elf_class == 2:
        if len(data) < 64:
            return [f"{name}: truncated ELF64 header"]
        phoff = struct.unpack_from("<Q", data, 32)[0]
        phentsize = struct.unpack_from("<H", data, 54)[0]
        phnum = struct.unpack_from("<H", data, 56)[0]
        min_phentsize = 56
        ph_format = "<IIQQQQQQ"
    else:
        if len(data) < 52:
            return [f"{name}: truncated ELF32 header"]
        phoff = struct.unpack_from("<I", data, 28)[0]
        phentsize = struct.unpack_from("<H", data, 42)[0]
        phnum = struct.unpack_from("<H", data, 44)[0]
        min_phentsize = 32
        ph_format = "<IIIIIIII"

    if phentsize < min_phentsize or phoff + phentsize * phnum > len(data):
        return [f"{name}: invalid ELF program-header table"]

    loads = 0
    for index in range(phnum):
        offset = phoff + index * phentsize
        fields = struct.unpack_from(ph_format, data, offset)
        p_type = fields[0]
        if p_type != 1:  # PT_LOAD
            continue
        loads += 1
        if elf_class == 2:
            p_offset, p_vaddr, p_align = fields[2], fields[3], fields[7]
        else:
            p_offset, p_vaddr, p_align = fields[1], fields[2], fields[7]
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
            entries = archive.namelist()
            for abi, elf_class in ANDROID_ABIS.items():
                native = [
                    name for name in entries
                    if name.startswith(f"lib/{abi}/") and name.endswith(".so")
                ]
                if not native:
                    errors.append(f"{apk}: no {abi} shared libraries found")
                    continue
                if f"lib/{abi}/libgojni.so" not in native:
                    errors.append(f"{apk}: openhongguo libgojni.so is missing from {abi}")
                for name in native:
                    errors.extend(verify_elf(f"{apk}!/{name}", archive.read(name), elf_class))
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
    print("All armeabi-v7a and arm64-v8a native libraries use 16 KB-compatible ELF LOAD alignment.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
