"""Small adb helpers for the emulator checks (standard library only)."""
import os
import re
import subprocess
import time
import xml.etree.ElementTree as ET

OUT = os.environ.get("CHECK_OUT", "emulator-out")
os.makedirs(OUT, exist_ok=True)


class CheckFailed(Exception):
    pass


def adb(*args, check=True, binary=False, timeout=120):
    r = subprocess.run(["adb", *args], capture_output=True, timeout=timeout)
    if check and r.returncode != 0:
        raise CheckFailed(f"adb {' '.join(args)}: {r.stdout.decode(errors='replace')} {r.stderr.decode(errors='replace')}")
    return r.stdout if binary else r.stdout.decode(errors="replace")


def shell(command, check=True, timeout=120):
    return adb("shell", command, check=check, timeout=timeout)


def ok(message):
    print("  ok  " + message, flush=True)


def wait_for(what, probe, timeout=30, every=1.0):
    end = time.time() + timeout
    last = None
    while time.time() < end:
        try:
            last = probe()
            if last:
                ok(what)
                return last
        except (CheckFailed, ET.ParseError, subprocess.TimeoutExpired) as error:
            last = error
        time.sleep(every)
    raise CheckFailed(f"timed out waiting for: {what} (last: {str(last)[:300]})")


def nodes():
    """Everything on screen as (text or description, centre x, centre y)."""
    shell("rm -f /sdcard/ui.xml; uiautomator dump /sdcard/ui.xml", timeout=60)
    root = ET.fromstring(shell("cat /sdcard/ui.xml"))
    found = []
    for node in root.iter("node"):
        box = [int(n) for n in re.findall(r"-?\d+", node.get("bounds", ""))]
        for text in (node.get("text"), node.get("content-desc")):
            if text and len(box) == 4:
                found.append((text, (box[0] + box[2]) // 2, (box[1] + box[3]) // 2))
    return found


def texts():
    return [n[0] for n in nodes()]


def see(text, timeout=30):
    return wait_for(f"screen shows {text!r}", lambda: any(text in t for t in texts()), timeout)


def tap(text, exact=True, last=False, timeout=20):
    def find():
        hits = [n for n in nodes() if (n[0] == text if exact else text in n[0])]
        return hits and hits[-1 if last else 0]
    _, x, y = wait_for(f"found {text!r}", find, timeout)
    shell(f"input tap {x} {y}")
    time.sleep(1.2)


def back():
    shell("input keyevent KEYCODE_BACK")
    time.sleep(1.2)


def screenshot(name):
    with open(os.path.join(OUT, name + ".png"), "wb") as f:
        f.write(adb("exec-out", "screencap", "-p", binary=True))


def alive(package):
    pid = shell(f"pidof {package}", check=False).strip()
    if not pid:
        raise CheckFailed(f"{package} is not running")
    return pid


def focused(package):
    return package in shell("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'", check=False)


def problems(package):
    """Crashes and ANRs of this app since the log was cleared."""
    log = adb("logcat", "-d", "-b", "main,system,crash", timeout=60)
    with open(os.path.join(OUT, "logcat.txt"), "w") as f:
        f.write(log)
    bad = []
    lines = log.splitlines()
    for i, line in enumerate(lines):
        crash = "FATAL EXCEPTION" in line and any(package in x for x in lines[i:i + 4])
        if crash or f"ANR in {package}" in line:
            bad.append("\n".join(lines[i:i + 25]))
    return bad


def sdk():
    return int(shell("getprop ro.build.version.sdk").strip())


def install(apk, package):
    shell(f"pm uninstall {package}", check=False)
    adb("install", "-r", apk, timeout=300)
    adb("logcat", "-c", check=False)


def launch(package, activity):
    shell(f"am start -W -n {package}/{activity}")
    wait_for(f"{package} is in front", lambda: focused(package), 40)


def become_root():
    adb("root", check=False)
    time.sleep(3)
    adb("wait-for-device")


def run(package, checks, final_check=None):
    """Runs the checks in order; always leaves a screenshot and the log behind."""
    failure = None
    try:
        for check in checks:
            print("== " + (check.__doc__ or check.__name__), flush=True)
            check()
            alive(package)
        if final_check:
            print("== " + (final_check.__doc__ or final_check.__name__), flush=True)
            final_check()
    except Exception as error:  # report every kind of failure the same way
        failure = f"{type(error).__name__}: {error}"
        try:
            screenshot("failure")
            print("screen: ", texts())
            print("app log:\n" + shell(f"logcat -d --pid=$(pidof {package}) | grep -v 'EGL\\|Compat' | tail -40", check=False))
        except Exception as nested:
            print("no screenshot:", nested)
    bad = problems(package)
    for trace in bad:
        print("\n--- app problem ---\n" + trace)
    if failure or bad:
        raise SystemExit("FAILED " + (failure or "the app crashed"))
    print("all checks passed")
