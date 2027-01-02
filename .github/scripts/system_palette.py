"""Signed emulator pixel guard for system color controls, no app-only test overlay."""
from collections import Counter
import json
import shlex
import time
from unittest.mock import patch
import re
import struct

def parse_argb(text):
    """Parse the Android overlay lookup output, not theme-setting seed guesses."""
    # Android overlay lookup prints either the final color, or an unresolved
    # reference followed by " -> " and the resolved TypedValue.
    resolved = text.strip().rsplit(" -> ",1)[-1]
    match = re.fullmatch(r"(?i)(?:#|0x)([0-9a-f]{8}|[0-9a-f]{6})", resolved)
    if match is None:
        raise AssertionError(f"Expected resolved Android framework ARGB value, got {text!r}")
    word = match.group(1)
    if len(word) == 8:
        if word[:2].lower() != "ff":
            raise AssertionError("Framework primary is not opaque")
        word = word[2:]
    return tuple(bytes.fromhex(word))

def control_pixels(raw, primary):
    """Sample the content band; count exact (±2 framebuffer rounding) primary.
    Status icons, app marks, thumbnails and navigation do not prove this check.
    """
    if len(raw) < 12:
        raise AssertionError("Invalid framebuffer")
    w, h, fmt = struct.unpack_from("<III", raw)
    channels = {1: 4, 2: 4, 3: 3}.get(fmt)
    if channels is None or not (100 <= w <= 4096 and 100 <= h <= 4096):
        raise AssertionError("Invalid framebuffer format or size")
    offset = len(raw) - w * h * channels
    if offset not in (12,16):
        raise AssertionError("Invalid framebuffer length")
    rgb = Counter()
    for y in range(round(h*.16), round(h*.86), 2):
        for x in range(round(w*.03), round(w*.97), 2):
            i = offset+(y*w+x)*channels
            rgb[raw[i:i+3]] += 1
    matches = sum(n for color,n in rgb.items() if all(abs(a-b)<=2 for a,b in zip(color, primary)))
    if matches < 12:
        raise AssertionError(f"No visible system-primary control pixels for {primary}: matches={matches}")
    return {"primary": "#%02X%02X%02X" % primary, "control_pixels_sampled": matches}

def assert_distinct(first, second):
    if max(abs(a-b) for a,b in zip(first,second)) < 12:
        raise AssertionError(f"Two genuinely different system primary colors required: {first}, {second}")

def inspect_palettes(shell, capture):
    """Disposable CI emulator only. Restore wallpaper overlay and night mode.
    capture(name, expected): real signed screen check, returning framebuffer.
    """
    overlay_key = "theme_customization_overlay_packages"
    previous_overlay = shell(f"settings get secure {overlay_key}").strip()
    previous_night = shell("settings get secure ui_night_mode").strip()
    api_level = int(shell("getprop ro.build.version.sdk").strip())
    if api_level < 31:
        raise AssertionError("Multi-palette fixture requires dynamic-color Android 12+")
    def current_primary(dark):
        key = ("system_primary_dark" if dark else "system_primary_light") if api_level >= 34 else ("system_accent1_200" if dark else "system_accent1_600")
        return parse_argb(shell(f"cmd overlay lookup android android:color/{key}").strip())
    seen = {}
    try:
        for index, seed in enumerate(("006E3C","B3261E")):
            payload = json.dumps({"android.theme.customization.system_palette":seed,
                                  "android.theme.customization.theme_style":"TONAL_SPOT"},
                                 separators=(",",":"))
            shell(f"settings put secure {overlay_key} {shlex.quote(payload)}")
            for dark in (False, True):
                mode = "dark" if dark else "light"
                shell("cmd uimode night " + ("yes" if dark else "no"))
                deadline = time.monotonic()+45
                while True:
                    time.sleep(2)
                    primary = current_primary(dark)
                    try:
                        if mode in seen:
                            assert_distinct(seen[mode],primary)
                        # Wait for both native resources AND actual Compose pixels
                        # to reflect the new wallpaper; no inference from seed.
                        evidence = capture(f"palette-{index+1}-{mode}", primary)
                        break
                    except AssertionError:
                        if time.monotonic() >= deadline:
                            raise
                print(f"  system palette {index+1}/{mode}: {evidence}",flush=True)
                seen[mode] = primary
    finally:
        if previous_overlay in ("null",""):
            shell(f"settings delete secure {overlay_key}")
        else:
            shell(f"settings put secure {overlay_key} {shlex.quote(previous_overlay)}")
        shell("cmd uimode night "+{"0":"auto","1":"no","2":"yes","3":"custom"}.get(previous_night,"auto"))
        time.sleep(4)

def self_test():
    assert parse_argb("#ffb1c5ff") == (177,197,255)
    assert parse_argb("0xff7a5520") == (122,85,32)
    assert parse_argb("@0x01060000 -> #ffb1c5ff") == (177,197,255)
    w,h = 160,320
    def frame(accent):
        result = bytearray(struct.pack("<IIII",w,h,1,0))
        for y in range(h):
            for x in range(w):
                c = accent if 50<x<110 and 95<y<130 else (28,28,28)
                result.extend((*c,255))
        return bytes(result)
    red,blue=(225,155,99),(158,190,255)
    assert_distinct(red,blue)
    assert control_pixels(frame(red),red)["control_pixels_sampled"] >= 12
    for check in (lambda: control_pixels(frame(red),blue),
                  lambda: assert_distinct(red,red),
                  lambda: parse_argb("#80ffffff"),
                  lambda: control_pixels(b"bad",red)):
        try:
            check()
        except AssertionError:
            continue
        raise RuntimeError("Accepted bad palette fixture")
    # No emulator/device commands here: simulate both mode/seed transitions and
    # prove restore is called even when a real screen capture would raise.
    def fake_session(fail):
        state = {"overlay":"original", "night":"auto", "seed":0}
        calls = []
        def shell(command):
            calls.append(command)
            if command.startswith("settings get secure theme_"):
                return "original"
            if command == "settings get secure ui_night_mode":
                return "0"
            if command == "getprop ro.build.version.sdk":
                return "34"
            if command.startswith("settings put secure theme_"):
                state["overlay"] = "original" if command.endswith("original") else "synthetic"
                state["seed"] = 2 if "B3261E" in command else 1
            if command.startswith("cmd uimode night "):
                state["night"] = command.rsplit(" ",1)[-1]
            if command.startswith("cmd overlay lookup "):
                color = red if state["seed"] == 1 else blue
                return "#ff%02x%02x%02x" % color
            return ""
        def capture(name, expected):
            if fail:
                raise RuntimeError("simulated capture error")
            return control_pixels(frame(expected),expected)
        with patch("time.sleep", return_value=None):
            try:
                inspect_palettes(shell,capture)
            except RuntimeError:
                if not fail:
                    raise
            else:
                if fail:
                    raise AssertionError("Capture error suppressed")
        assert state["overlay"] == "original" and state["night"] == "auto", calls
    fake_session(False)
    fake_session(True)
    print("System-primary framebuffer and restore checks passed")
if __name__ == "__main__":
    self_test()
