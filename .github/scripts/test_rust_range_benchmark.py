import http.server
import json
import tempfile
import threading
import unittest
import zipfile
from pathlib import Path

from rust_range_benchmark import apk_sizes, compare_http, proc_sample


class RustRangeBenchmarkTest(unittest.TestCase):
    def test_apk_sizes_exclude_signing_and_preserve_native_abis(self):
        with tempfile.TemporaryDirectory() as d:
            apk = Path(d) / "fixture.apk"
            with zipfile.ZipFile(apk, "w", compression=zipfile.ZIP_DEFLATED) as z:
                z.writestr("META-INF/signature", b"cert")
                z.writestr("lib/arm64-v8a/libn2k02_http_range.so", b"x" * 1000)
                z.writestr("lib/x86_64/libother.so", b"y" * 1000)
                z.writestr("classes.dex", b"z" * 500)
            sizes = apk_sizes(apk)
            self.assertEqual(sizes["rust_uncompressed_bytes"], 1000)
            self.assertEqual(sizes["rust_abis"], ["arm64-v8a"])
            self.assertGreater(sizes["native_compressed_bytes"], sizes["rust_compressed_bytes"])
            self.assertLess(sizes["zip_payload_compressed_bytes"], sizes["apk_bytes"])

    def test_proc_cpu_and_pss(self):
        def shell(command, check=True):
            if command.startswith("pidof"): return "42"
            if command.startswith("cat"): return "42 (name with spaces) S " + " ".join(map(str, range(1, 24)))
            return "TOTAL PSS: 42"
        self.assertEqual(proc_sample(shell, "fixture"), {"pid": "42", "cpu_ticks": 23, "pss_kib": 42})

    def test_compare_verifies_real_range_bytes_and_records_samples(self):
        sample = bytes((i * 73 + 5) % 256 for i in range(300_000))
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
