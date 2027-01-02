"""Compare the published stable APK and candidate on the same disposable emulator.

No performance pass/fail thresholds: CPU ticks, latency and PSS are observations, not battery
or real-network guarantees. Exact bytes/statuses and the native-use marker are correctness gates.
"""
from pathlib import Path
import hashlib
import http.client
import json
import os
import re
import statistics
import shlex
import subprocess
import time
import urllib.request
import zipfile

from reliability import parse_pss, record


def apk_sizes(path):
    with zipfile.ZipFile(path) as z:
        entries = z.infolist()
        native = [i for i in entries if i.filename.startswith("lib/") and i.filename.endswith(".so")]
        legacy = [i for i in native if i.filename.endswith("/libn2k02_http_range.so")]
        shared = [i for i in native if i.filename.endswith("/libn2k02_networkcore_lan.so")]
        speech = [i for i in native if i.filename.endswith("/libn2k02_speech_pcm.so")]
        rust = legacy + shared
        return {
            "apk_bytes": Path(path).stat().st_size,
            "native_compressed_bytes": sum(i.compress_size for i in native),
            "rust_compressed_bytes": sum(i.compress_size for i in rust),
            "rust_uncompressed_bytes": sum(i.file_size for i in rust),
            "rust_abis": sorted(i.filename.split("/")[1] for i in rust),
            "shared_lan_abis": sorted(i.filename.split("/")[1] for i in shared),
            "speech_pcm_compressed_bytes": sum(i.compress_size for i in speech),
            "speech_pcm_abis": sorted(i.filename.split("/")[1] for i in speech),
            "legacy_range_files": len(legacy),
            # The emulator candidate is re-signed by a disposable key, so report payload separately.
            "zip_payload_compressed_bytes": sum(i.compress_size for i in entries
                                                if not i.filename.startswith("META-INF/")),
        }


def stable_apk(repo, candidate, out):
    work = Path(out).parent / "rust-reference-stable.apk"
    headers = {"Accept": "application/vnd.github+json", "User-Agent": "N2K02-emulator-check"}
    token = os.getenv("GH_TOKEN")
    if token:
        headers["Authorization"] = f"Bearer {token}"
    url = f"https://api.github.com/repos/N2K02/{repo}/releases/latest"
    with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=60) as response:
        release = json.load(response)
    apks = [a for a in release.get("assets", []) if a.get("name", "").endswith(".apk")]
    if release.get("draft") or release.get("prerelease") or len(apks) != 1:
        raise AssertionError("Expected a single published stable APK")
    asset = apks[0]
    # The public HTTPS download needs no token; only the API metadata request uses one.
    for delay in (3, 10, 0):
        try:
            urllib.request.urlretrieve(asset["browser_download_url"], work)
            break
        except OSError:
            if not delay:
                raise
            time.sleep(delay)
    digest = hashlib.sha256(work.read_bytes()).hexdigest()
    if asset.get("digest") != f"sha256:{digest}" or work.stat().st_size != asset["size"]:
        raise AssertionError("Stable reference APK digest/size does not match the published asset")
    sdk = Path(os.environ.get("ANDROID_HOME") or os.environ["ANDROID_SDK_ROOT"])
    signer = sorted(sdk.glob("build-tools/*/apksigner"), key=lambda p: tuple(
        int(x) for x in re.findall(r"\d+", p.parent.name)))[-1]
    certs = subprocess.check_output([str(signer), "verify", "--print-certs", str(work)], text=True)
    cert_sha = [line for line in certs.splitlines() if "certificate SHA-256 digest" in line]
    if not cert_sha:
        raise AssertionError("Published stable reference has no verified signing certificate")
    stable, tested = apk_sizes(work), apk_sizes(candidate)
    expected = ["arm64-v8a", "armeabi-v7a", "x86_64"]
    if tested["rust_abis"] != expected or tested["shared_lan_abis"] != expected or tested["legacy_range_files"] != 0:
        raise AssertionError(f"Candidate must contain only one shared LAN parser for every existing ABI: {tested['rust_abis']}")
    result = {"stable_release": release["tag_name"], "stable_target": release["target_commitish"],
              "stable_sha256": digest,
              "stable_asset_url": asset["browser_download_url"], "stable_signer": cert_sha,
              "stable": stable, "candidate": tested}
    record(out, "rust-apk-sizes", result)
    print(f"  APK payload comparison: {result}", flush=True)
    return str(work)


def verify_reference_version(shell, package, out):
    info = json.loads((Path(out) / "rust-apk-sizes.json").read_text())
    version = info["stable_release"].removeprefix("v")
    dump = shell(f"dumpsys package {package}")
    found = re.search(r"^\s*versionName=(.+)$", dump, re.M)
    if not found or found.group(1).strip() != version:
        raise AssertionError(f"Installed signed stable version does not match {version}")
    print(f"  installed published stable versionName={version}", flush=True)



def label_app_fixtures(shell, package, paths):
    """Assign ONLY synthetic files in this disposable emulator to the newly installed app.

    The signed stable and separately installed candidate can receive different app UIDs and
    SELinux categories. A root adb push or generic restorecon can leave the old categories.
    Read the current app data directory's category from /data/user/0, never reuse the previous
    installation's label and never disable SELinux. Verify every generated fixture.
    """
    if not re.fullmatch(r"[A-Za-z0-9_.]+", package):
        raise AssertionError("Invalid fixture package")
    root = f"/data/user/0/{package}"
    fixture_root = f"/data/data/{package}/files"
    if any(not (path == fixture_root or path.startswith(fixture_root + "/")) or
           ".." in Path(path).parts for path in paths):
        raise AssertionError("Refusing to relabel non-fixture data")
    owner = shell(f"stat -c %u:%g {root}").strip()
    label = shell(f"ls -Zd {root}").strip().split()[0]
    if not re.fullmatch(r"\d+:\d+", owner) or not re.fullmatch(
            r"u:object_r:app_data_file:s0:c\d+(?:,c\d+)*", label):
        raise AssertionError(f"Unexpected current app data owner or SELinux context: {owner}, {label}")
    quoted = " ".join(shlex.quote(p) for p in paths)
    shell(f"chown {owner} {quoted}")
    shell(f"chcon {label} {quoted}")
    for path in paths:
        target = shlex.quote(path)
        current_owner = shell(f"stat -c %u:%g {target}").strip()
        current_label = shell(f"ls -Zd {target}").strip().split()[0]
        if current_owner != owner or current_label != label:
            raise AssertionError(f"Synthetic fixture failed current-app owner/context verification: {path}")
    print("  synthetic fixtures have the currently installed app's owner and SELinux context", flush=True)


def proc_sample(shell, package):
    pids = shell(f"pidof {package}", check=False).split()
    if len(pids) != 1 or not pids[0].isdigit():
        raise AssertionError("Range benchmark needs the real app process running")
    pid = pids[0]
    raw = shell(f"cat /proc/{pid}/stat", check=False)
    ticks = None
    if ")" in raw:
        fields = raw.rsplit(")", 1)[1].split()
        try:
            ticks = int(fields[11]) + int(fields[12])
        except (IndexError, ValueError):
            pass
    return {"pid": pid, "cpu_ticks": ticks,
            "pss_kib": parse_pss(shell(f"dumpsys meminfo {package}"))}


def compare_http(shell, out, package, port, path, auth, sample, label):
    """Same deterministic range workload; assert actual response bytes every time."""
    if len(sample) < 280_000:
        raise AssertionError("Benchmark fixture is too short")
    ranges = [(i * 7919 % 210_000, i % 7 * 4096 + 4096) for i in range(96)]
    def read(start, length):
        end = start + length - 1
        c = http.client.HTTPConnection("127.0.0.1", port, timeout=20)
        t = time.perf_counter_ns()
        try:
            c.request("GET", path, headers={**auth, "Range": f"bytes={start}-{end}"})
            r = c.getresponse()
            headers_ns = time.perf_counter_ns() - t
            data = r.read()
            if r.status != 206 or data != sample[start:end + 1]:
                raise AssertionError("Range benchmark returned incorrect bytes/status")
            return headers_ns / 1_000_000, (time.perf_counter_ns() - t) / 1_000_000
        finally:
            c.close()
    for start, size in ranges[:8]:  # warm both implementations using the same requests
        read(start, size)
    rounds = []
    for _ in range(3):
        before = proc_sample(shell, package)
        begin = time.perf_counter()
        times = [read(start, size) for start, size in ranges]
        elapsed = time.perf_counter() - begin
        after = proc_sample(shell, package)
        if before["pid"] != after["pid"]:
            raise AssertionError("App process changed during HTTP benchmark")
        latencies = sorted(t[0] for t in times)
        ticks = (after["cpu_ticks"] - before["cpu_ticks"]
                 if after["cpu_ticks"] is not None and before["cpu_ticks"] is not None else None)
        rounds.append({"requests": len(ranges), "bytes": sum(size for _, size in ranges),
                       "elapsed_s": elapsed, "headers_ms_median": statistics.median(latencies),
                       "headers_ms_p95": latencies[(95 * len(latencies)) // 100 - 1],
                       "request_ms_median": statistics.median(t[1] for t in times),
                       "throughput_mib_per_s": sum(size for _, size in ranges) / elapsed / 1048576,
                       "app_cpu_ticks": ticks, "pss_before_kib": before["pss_kib"],
                       "pss_after_kib": after["pss_kib"]})
    result = {"label": label, "rounds": rounds,
              "note": "Synthetic localhost through adb forwarding; not actual Wi-Fi, battery or TV speed."}
    record(out, f"rust-http-{label}", result)
    print(f"  HTTP benchmark: {result}", flush=True)
