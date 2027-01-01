import http.server
import json
import tempfile
import random
import threading
import unittest
from unittest.mock import patch
import zipfile
from pathlib import Path

from rust_range_benchmark import apk_sizes, compare_http, proc_sample, label_app_fixtures


class RustRangeBenchmarkTest(unittest.TestCase):
    def test_apk_sizes_exclude_signing_and_preserve_native_abis(self):
        with tempfile.TemporaryDirectory() as d:
            apk = Path(d) / "fixture.apk"
            with zipfile.ZipFile(apk, "w", compression=zipfile.ZIP_DEFLATED) as z:
                z.writestr("META-INF/signature", b"cert")
                z.writestr("lib/arm64-v8a/libn2k02_networkcore_lan.so", b"x" * 1000)
                z.writestr("lib/x86_64/libother.so", b"y" * 1000)
                z.writestr("classes.dex", b"z" * 500)
            sizes = apk_sizes(apk)
            self.assertEqual(sizes["rust_uncompressed_bytes"], 1000)
            self.assertEqual(sizes["rust_abis"], ["arm64-v8a"])
            self.assertEqual(sizes["shared_lan_abis"], ["arm64-v8a"])
            self.assertEqual(sizes["legacy_range_files"], 0)
            self.assertGreater(sizes["native_compressed_bytes"], sizes["rust_compressed_bytes"])
            self.assertLess(sizes["zip_payload_compressed_bytes"], sizes["apk_bytes"])

    def test_sizes_detect_legacy_duplicate_native_payload(self):
        with tempfile.TemporaryDirectory() as d:
            apk = Path(d) / "duplicate.apk"
            with zipfile.ZipFile(apk, "w") as z:
                z.writestr("lib/arm64-v8a/libn2k02_http_range.so", b"old")
                z.writestr("lib/arm64-v8a/libn2k02_networkcore_lan.so", b"new")
            sizes = apk_sizes(apk)
            self.assertEqual(sizes["legacy_range_files"], 1)
            self.assertEqual(sizes["shared_lan_abis"], ["arm64-v8a"])
            self.assertEqual(sizes["rust_abis"], ["arm64-v8a", "arm64-v8a"])

    def test_proc_cpu_and_pss(self):
        def shell(command, check=True):
            if command.startswith("pidof"): return "42"
            if command.startswith("cat"): return "42 (name with spaces) S " + " ".join(map(str, range(1, 24)))
            return "TOTAL PSS: 42"
        self.assertEqual(proc_sample(shell, "fixture"), {"pid": "42", "cpu_ticks": 23, "pss_kib": 42})

    def test_reinstall_fixture_uses_current_owner_and_categories(self):
        root = "/data/user/0/com.pixelcast.app"
        path = "/data/data/com.pixelcast.app/files/one.mp4"
        previous = "u:object_r:app_data_file:s0:c237,c256,c512,c768"
        current = "u:object_r:app_data_file:s0:c238,c256,c512,c768"
        state = {"owner": "10237:10237", "label": previous}
        commands = []
        def shell(command):
            commands.append(command)
            if command == f"stat -c %u:%g {root}": return "10238:10238"
            if command == f"ls -Zd {root}": return current + " " + root
            if command == f"chown 10238:10238 {path}":
                state["owner"] = "10238:10238"
                return ""
            if command == f"chcon {current} {path}":
                state["label"] = current
                return ""
            if command == f"stat -c %u:%g {path}": return state["owner"]
            if command == f"ls -Zd {path}": return state["label"] + " " + path
            self.fail(f"Unexpected command: {command}")
        label_app_fixtures(shell, "com.pixelcast.app", [path])
        self.assertEqual(state, {"owner": "10238:10238", "label": current})
        self.assertFalse(any("setenforce" in command for command in commands))
        with self.assertRaises(AssertionError):
            label_app_fixtures(shell, "com.pixelcast.app", ["/data/local/tmp/other"])
        # A chcon that claims success but leaves the old category is a hard test failure.
        def broken_shell(command):
            return "" if command.startswith("chcon") else shell(command)
        state["label"] = previous
        with self.assertRaises(AssertionError):
            label_app_fixtures(broken_shell, "com.pixelcast.app", [path])

    def test_subtitle_fixtures_relabel_before_actual_share(self):
        # Exercise the whole subtitle test orchestration without network/device access.
        # Each fixture must use the exact-current-package labeller after writing and before
        # sharing it with the app. A blanket restorecon could reset already verified files.
        with tempfile.TemporaryDirectory() as d, patch.dict("os.environ", {"CHECK_OUT": d}):
            import emulator_check as check
        events = []
        provide_segmentation_marker = True
        provide_fractional_marker = True
        provide_direct_marker = True
        def shell(command, **kwargs):
            events.append(("shell", command))
            if command.startswith("cat "):
                return "00:00:03,000 --> 00:00:04,000 one zero eight three"
            return ""
        def adb(*args, **kwargs):
            events.append(("adb", args))
            if args[:2] == ("logcat", "-d") and "SpeechPcm:I" in args:
                return ("actual Rust integer PCM resampler used" +
                        ("\nactual Rust subtitle segmentation used" if provide_segmentation_marker else "") +
                        ("\nactual Rust fractional PCM resampler used" if provide_fractional_marker else "") +
                        ("\nactual Rust direct PCM buffer used" if provide_direct_marker else ""))
            return ""
        def label(actual_shell, package, paths):
            self.assertIs(actual_shell, shell)
            self.assertEqual(package, check.PACKAGE)
            events.append(("label", tuple(paths)))
        def capture(actual_adb, actual_shell, package, out, name, expected, header=None):
            self.assertIs(actual_adb, adb)
            self.assertIs(actual_shell, shell)
            self.assertEqual(package, check.PACKAGE)
            self.assertEqual(name, "12-subtitle-settings")
            self.assertEqual(header, ("Settings", "PixelCast"))
            self.assertTrue({"Subtitles", "Make subtitles by itself", "Downloaded language", "Remove"}.issubset(expected))
            events.append(("layout", name))
        with patch.multiple(check, shell=shell, adb=adb, label_app_fixtures=label,
                            capture_layout=capture,
                            tap=lambda *a, **k: None, see=lambda *a, **k: None,
                            screenshot=lambda *a, **k: None, back=lambda: None,
                            wait_for=lambda *a, **k: True, ok=lambda *a, **k: None), \
             patch.object(check.urllib.request, "urlretrieve"), \
             patch.object(check.subprocess, "run"):
            check.listens()
            provide_segmentation_marker = False
            with self.assertRaisesRegex(check.CheckFailed, "did not execute Rust subtitle segmentation"):
                check.listens()
            provide_segmentation_marker = True
            provide_fractional_marker = False
            with self.assertRaisesRegex(check.CheckFailed, "did not execute Rust fractional PCM"):
                check.listens()
            provide_fractional_marker = True
            provide_direct_marker = False
            with self.assertRaisesRegex(check.CheckFailed, "real decoder direct PCM path not exercised"):
                check.listens()
        self.assertIn(("layout", "12-subtitle-settings"), events)
        for name, write_kind, write_fragment in (
                ("talk.mp4", "adb", f"{check.FILES}/talk.mp4"),
                ("again.mp4", "adb", f"{check.FILES}/again.mp4")):
            path = f"{check.FILES}/{name}"
            written = next(i for i, (kind, value) in enumerate(events)
                           if kind == write_kind and write_fragment in value)
            labelled = events.index(("label", (path,)))
            shared = next(i for i, (kind, value) in enumerate(events)
                          if kind == "shell" and "android.intent.action.SEND" in value
                          and value.endswith(f"file://{path}"))
            self.assertLess(written, labelled)
            self.assertLess(labelled, shared)
        self.assertFalse(any("restorecon" in str(value) or "setenforce" in str(value)
                             for _, value in events))

    def test_compare_verifies_real_range_bytes_and_records_samples(self):
        sample = random.Random(300073).randbytes(300_000)
        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *_): pass
            def do_GET(self):
                start, end = map(int, self.headers["Range"].removeprefix("bytes=").split("-"))
                body = sample[start:end + 1]
                self.send_response(206)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
        def shell(command, check=True):
            if command.startswith("pidof"): return "42"
            if command.startswith("cat"): return "permission denied"
            return "TOTAL PSS: 42"
        with http.server.HTTPServer(("127.0.0.1", 0), Handler) as server:
            worker = threading.Thread(target=server.serve_forever, daemon=True)
            worker.start()
            try:
                with tempfile.TemporaryDirectory() as d:
                    compare_http(shell, d, "fixture", server.server_address[1],
                                 "/media", {}, sample, "stable")
                    result = json.loads((Path(d) / "rust-http-stable.json").read_text())
                    self.assertEqual(len(result["rounds"]), 3)
                    self.assertEqual(result["rounds"][0]["requests"], 96)
                    self.assertEqual(result["rounds"][0]["pss_after_kib"], 42)
                    self.assertIsNone(result["rounds"][0]["app_cpu_ticks"])
            finally:
                server.shutdown()
                worker.join()


if __name__ == "__main__":
    unittest.main()
