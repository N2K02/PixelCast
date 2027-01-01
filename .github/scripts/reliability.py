"""Reliability evidence from the throwaway release emulator, never a real phone."""
import json
from neutral_palette import neutral_frame
from pathlib import Path
import re
import struct
import time
import xml.etree.ElementTree as ET


def parse_start(output):
    return {key: int(m.group(1)) if (m := re.search(rf"^{key}:\s*(\d+)", output, re.M)) else None
            for key in ("TotalTime", "WaitTime")}


def parse_pss(output):
    match = re.search(r"TOTAL PSS:\s*([\d,]+)", output) or re.search(r"^\s*TOTAL\s+([\d,]+)", output, re.M)
    return int(match.group(1).replace(",", "")) if match else None


def record(out, name, value):
    (Path(out) / f"{name}.json").write_text(json.dumps(value, indent=2) + "\n")


def cold_start_baseline(shell, package, out):
    # Force-stop ONLY for the intentionally cold startup baseline, never for Quit validation.
    samples = []
    for _ in range(3):
        shell(f"am force-stop {package}")
        result = shell(f"am start -W -n {package}/.MainActivity")
        time.sleep(3)
        samples.append({**parse_start(result), "pss_kib_after_3s": parse_pss(shell(f"dumpsys meminfo {package}"))})
    record(out, "cold-start", {"api": shell("getprop ro.build.version.sdk").strip(),
                                 "model": shell("getprop ro.product.model").strip(),
                                 "display": shell("wm size").strip(),
                                 "samples": samples,
                                 "note": "Emulator cold launches; not physical battery or latency."})


def validate_layout(xml, png, package, expected, header=None):
    if png[:8] != b"\x89PNG\r\n\x1a\n" or len(png) < 24:
        raise AssertionError("Screenshot is not a PNG")
    width, height = struct.unpack(">II", png[16:24])
    root = ET.fromstring(xml[xml.index("<"):])
    visible = {}
    for node in root.iter("node"):
        if node.get("package") != package:
            continue
        bounds = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
        if not bounds:
            continue
        left, top, right, bottom = map(int, bounds.groups())
        if not (0 <= left < right <= width and 0 <= top < bottom <= height):
            continue
        for label in (node.get("text"), node.get("content-desc")):
            if label:
                visible.setdefault(label, set()).add((left, top, right, bottom))
    missing = set(expected) - set(visible)
    if missing:
        raise AssertionError(f"Missing or offscreen UI labels: {sorted(missing)}")
    if header:
        page, app = header
        pairs = [(p, a) for p in visible.get(page, ()) for a in visible.get(app, ())
                 if p[2] <= a[0] and max(p[1], a[1]) < min(p[3], a[3])
                 and p[1] < height // 4]
        if len(pairs) != 1:
            raise AssertionError(f"Expected one aligned {page!r} and {app!r} header, found {len(pairs)}")
    return width, height


def capture_layout(adb, shell, package, out, name, expected, header=None):
    shell("rm -f /sdcard/reliability.xml; uiautomator dump /sdcard/reliability.xml")
    xml = shell("cat /sdcard/reliability.xml")
    png = adb("exec-out", "screencap", "-p", binary=True)
    (Path(out) / f"{name}.xml").write_text(xml)
    (Path(out) / f"{name}.png").write_bytes(png)
    validate_layout(xml, png, package, expected, header)
    if "dark-large" in name:
        evidence = neutral_frame(adb("exec-out", "screencap", binary=True))
        record(out, name + "-neutral-colors", evidence)
        print(f"  neutral charcoal palette verified: {evidence}")


def service_records(shell, package, names):
    dump = shell(f"dumpsys activity services {package}")
    return [line.strip() for line in dump.splitlines()
            if "ServiceRecord{" in line and any(name in line for name in names)]


def assert_quit(shell, package, names, extra=lambda: True, settle=12):
    def stopped():
        focus = shell("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'", check=False)
        return package not in focus and not service_records(shell, package, names) and extra()
    deadline = time.monotonic() + settle
    while time.monotonic() < deadline:
        if stopped():
            break
        time.sleep(1)
    else:
        raise AssertionError(f"Quit did not release app resources: {service_records(shell, package, names)}")
    # A service can initially stop and be restarted by a job, a listener, or an old command.
    for _ in range(4):
        time.sleep(2)
        if not stopped():
            raise AssertionError("Quit did not stay stopped")
