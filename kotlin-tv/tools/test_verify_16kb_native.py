import importlib.util
import tempfile
import unittest
import zipfile
from pathlib import Path

SCRIPT = Path(__file__).with_name("verify_16kb_native.py")
SPEC = importlib.util.spec_from_file_location("verify_16kb_native", SCRIPT)
VERIFY = importlib.util.module_from_spec(SPEC)
assert SPEC and SPEC.loader
SPEC.loader.exec_module(VERIFY)


def elf32(alignment: int = 0x4000) -> bytes:
    data = bytearray(52 + 32 + 1)
    data[:4] = bytes((0x7F, 0x45, 0x4C, 0x46))
    data[4:6] = bytes((1, 1))
    import struct
    struct.pack_into("<I", data, 28, 52)
    struct.pack_into("<H", data, 42, 32)
    struct.pack_into("<H", data, 44, 1)
    struct.pack_into("<IIIIIIII", data, 52, 1, 0, 0x4000, 0x4000, 1, 1, 5, alignment)
    return bytes(data)


def elf64(alignment: int = 0x4000) -> bytes:
    data = bytearray(64 + 56 + 1)
    data[:4] = bytes((0x7F, 0x45, 0x4C, 0x46))
    data[4:6] = bytes((2, 1))
    import struct
    struct.pack_into("<Q", data, 32, 64)
    struct.pack_into("<H", data, 54, 56)
    struct.pack_into("<H", data, 56, 1)
    struct.pack_into("<IIQQQQQQ", data, 64, 1, 5, 0, 0x4000, 0x4000, 1, 1, alignment)
    return bytes(data)


class Verify16KbNativeTest(unittest.TestCase):
    def test_accepts_elf32_and_elf64_with_16kb_load_alignment(self):
        self.assertEqual([], VERIFY.verify_elf("arm32.so", elf32(), 1))
        self.assertEqual([], VERIFY.verify_elf("arm64.so", elf64(), 2))

    def test_rejects_4kb_arm32_load_alignment(self):
        errors = VERIFY.verify_elf("libgojni.so", elf32(0x1000), 1)
        self.assertTrue(any("p_align=0x1000" in error for error in errors), errors)

    def test_rejects_wrong_elf_class_for_abi(self):
        errors = VERIFY.verify_elf("armeabi-v7a/libgojni.so", elf64(), 1)
        self.assertTrue(any("expected ELF32" in error for error in errors), errors)

    def test_apk_must_contain_openhongguo_for_both_arm_abis(self):
        with tempfile.TemporaryDirectory() as directory:
            apk = Path(directory) / "universal.apk"
            with zipfile.ZipFile(apk, "w") as archive:
                archive.writestr("lib/arm64-v8a/libgojni.so", elf64())
                archive.writestr("lib/armeabi-v7a/libgojni.so", elf32())
                archive.writestr("lib/arm64-v8a/libother.so", elf64())
                archive.writestr("lib/armeabi-v7a/libother.so", elf32())
            self.assertEqual([], VERIFY.verify_apk(apk))

    def test_apk_fails_when_arm32_sdk_library_is_missing(self):
        with tempfile.TemporaryDirectory() as directory:
            apk = Path(directory) / "arm64-only.apk"
            with zipfile.ZipFile(apk, "w") as archive:
                archive.writestr("lib/arm64-v8a/libgojni.so", elf64())
            errors = VERIFY.verify_apk(apk)
            self.assertTrue(any("no armeabi-v7a" in error for error in errors), errors)


if __name__ == "__main__":
    unittest.main()
