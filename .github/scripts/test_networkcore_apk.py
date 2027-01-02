import importlib.util
import pathlib
import struct
import tempfile
import unittest
from unittest.mock import patch
from types import SimpleNamespace
import zipfile

path = pathlib.Path(__file__).with_name("verify-networkcore-apk.py")
spec = importlib.util.spec_from_file_location("networkcore_apk", path)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


def elf(abi, alignment=16384):
    cls, machine = module.ABIS[abi]
    data = bytearray(128)
    data[:6] = b"\x7fELF" + bytes([cls, 1])
    struct.pack_into("<H", data, 18, machine)
    if cls == 2:
        struct.pack_into("<Q", data, 32, 64)
        struct.pack_into("<HH", data, 54, 56, 1)
        struct.pack_into("<IIQQQQQQ", data, 64, 1, 5, 0, 0, 0, 0, 0, alignment)
    else:
        struct.pack_into("<I", data, 28, 64)
        struct.pack_into("<HH", data, 42, 32, 1)
        struct.pack_into("<IIIIIIII", data, 64, 1, 0, 0, 0, 0, 0, 5, alignment)
    return bytes(data)


def export_table(names):
    return "\n".join(f"{i}: 00000000 4 FUNC GLOBAL DEFAULT 12 {name}"
                     for i, name in enumerate(sorted(names), 1))


class NetworkCoreApkTest(unittest.TestCase):
    def test_all_three_abis_required_libraries_and_alignment(self):
        with tempfile.TemporaryDirectory() as folder:
            apk_path = pathlib.Path(folder) / "valid.apk"
            with zipfile.ZipFile(apk_path, "w") as apk:
                for abi in module.ABIS:
                    for lib in module.LIBS:
                        apk.writestr(f"lib/{abi}/{lib}", elf(abi))
            with patch.object(module.subprocess, "run", return_value=SimpleNamespace(
                    stdout=export_table(module.UPDATER_EXPORTS))) as readelf:
                module.verify_apk(apk_path)
                self.assertEqual(readelf.call_count, len(module.ABIS))
                self.assertTrue(all(call.args[0][:3] == ["readelf", "--dyn-syms", "--wide"]
                                    for call in readelf.call_args_list))

    def test_exact_updater_native_exports(self):
        expected = module.UPDATER_EXPORTS
        module.verify_updater_exports(export_table(expected))
        for invalid in (expected - {next(iter(expected))},
                        expected | {"Java_dev_n2k02_networkcore_RustCore_plan"},
                        expected | {"Java_dev_n2k02_networkcore_ArnePassiveNative_sampleNative"},
                        set()):
            with self.subTest(invalid=invalid), self.assertRaisesRegex(ValueError, "Wrong updater-only JNI"):
                module.verify_updater_exports(export_table(invalid))
        self.assertRaises(ValueError, module.verify_updater_exports,
                          export_table(expected).replace("DEFAULT 12", "DEFAULT UND"))

    def test_reject_full_exports_in_packaged_library(self):
        with tempfile.TemporaryDirectory() as folder:
            apk_path = pathlib.Path(folder) / "full.apk"
            with zipfile.ZipFile(apk_path, "w") as apk:
                for abi in module.ABIS:
                    for lib in module.LIBS:
                        apk.writestr(f"lib/{abi}/{lib}", elf(abi))
            with patch.object(module.subprocess, "run", return_value=SimpleNamespace(
                    stdout=export_table(module.UPDATER_EXPORTS | {"Java_dev_n2k02_networkcore_RustCore_plan"}))):
                with self.assertRaisesRegex(ValueError, "Wrong updater-only JNI"):
                    module.verify_apk(apk_path)

    def test_reject_retired_updater_metadata_jni(self):
        with tempfile.TemporaryDirectory() as folder:
            apk_path = pathlib.Path(folder) / "invalid-updater.apk"
            with zipfile.ZipFile(apk_path, "w") as apk:
                for abi in module.ABIS:
                    for lib in module.LIBS:
                        apk.writestr(f"lib/{abi}/{lib}", elf(abi))
                apk.writestr("lib/arm64-v8a/libn2k02_updater_metadata.so", elf("arm64-v8a") + b"Java_dev_n2k02_updater_NativeMetadataScanner_nativeScan")
            with self.assertRaisesRegex(ValueError, "Retired updater metadata JNI"):
                module.verify_apk(apk_path)

    def test_reject_incomplete(self):
        with tempfile.TemporaryDirectory() as folder:
            apk_path = pathlib.Path(folder) / "missing.apk"
            with zipfile.ZipFile(apk_path, "w") as apk:
                apk.writestr(f"lib/x86_64/{module.LIBS[0]}", elf("x86_64"))
            with self.assertRaises(ValueError):
                module.verify_apk(apk_path)

    def test_reject_misaligned_and_truncated(self):
        for abi in module.ABIS:
            with self.subTest(abi=abi):
                with self.assertRaises(ValueError):
                    module.verify_elf(elf(abi, alignment=4096), abi)
                with self.assertRaises(ValueError):
                    module.verify_elf(elf(abi)[:65], abi)

    def test_reject_wrong_machine(self):
        with self.assertRaises(ValueError):
            module.verify_elf(elf("x86_64"), "arm64-v8a")

    def test_reject_legacy_or_wrong_abi(self):
        for path in ("lib/x86_64/libn2k02_http_range.so", "lib/x86/libn2k02_networkcore_lan.so", "lib/x86/libn2k02_network_jni.so"):
            with self.subTest(path=path), tempfile.TemporaryDirectory() as folder:
                apk_path = pathlib.Path(folder) / "wrong.apk"
                with zipfile.ZipFile(apk_path, "w") as apk:
                    for abi in module.ABIS:
                        for lib in module.LIBS:
                            apk.writestr(f"lib/{abi}/{lib}", elf(abi))
                    apk.writestr(path, elf("x86_64"))
                with self.assertRaises(ValueError):
                    module.verify_apk(apk_path)
