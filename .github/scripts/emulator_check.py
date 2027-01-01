#!/usr/bin/env python3
"""Runs the release build of PixelCast against a pretend DLNA TV.

The TV below answers the same UPnP calls as a real one, so this covers what unit tests can't:
start-up of the shrunk build, permissions, casting, queue, resume, and recovery.
"""
import http.client
from rust_range_benchmark import stable_apk, compare_http, verify_reference_version, label_app_fixtures
from reliability import assert_quit, capture_layout, cold_start_baseline, record
import os
import random
import re
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request
import zipfile
from html import unescape
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from system_palette import inspect_palettes, control_pixels, parse_argb
from neutral_palette import neutral_frame, updater_hero_frame
from emulator import (CheckFailed, OUT, adb, alive, back, become_root, install, launch, ok, run, screenshot, sdk, see,
                      shell, tap, texts, wait_for)

PACKAGE = "com.pixelcast.app"
FILES = f"/data/data/{PACKAGE}/files"
HOUR = 3600


class Tv:
    state, position, duration, volume, muted = "NO_MEDIA_PRESENT", 0.0, HOUR, 20, 0
    uri, metadata, seeks, plays, refuse = "", "", [], 0, ""
    since = time.time()
    forgot = False  # it let go of the file, and plays only once it gets it again
    log = []

    def now(self):
        return self.position + (time.time() - self.since if self.state == "PLAYING" else 0)

    def set(self, state, position=None):
        self.position = self.now() if position is None else position
        self.since = time.time()
        self.state = state


tv = Tv()


def clock(seconds):
    s = int(seconds)
    return f"{s // 3600}:{s // 60 % 60:02d}:{s % 60:02d}"


class Control(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"])).decode()
        action = self.headers["SOAPACTION"].strip('"').split("#")[1]
        if tv.refuse in (action, "everything") or (tv.forgot and action == "Play"):
            self.answer(500, "<errorCode>701</errorCode><errorDescription>Transition not available</errorDescription>")
            return
        tv.log.append((time.time(), action))
        value = lambda tag: unescape(re.search(f"<{tag}>(.*?)</{tag}>", body, re.S).group(1))
        out = ""
        if action == "SetAVTransportURI":
            tv.uri, tv.metadata, tv.forgot = value("CurrentURI"), value("CurrentURIMetaData"), False
            tv.set("STOPPED", 0)
        elif action == "Play":
            tv.plays += 1
            tv.set("PLAYING", 0 if tv.state == "STOPPED" else None)
        elif action == "Pause":
            tv.set("PAUSED_PLAYBACK")
        elif action == "Stop":
            tv.set("STOPPED", 0)
        elif action == "Seek":
            h, m, s = value("Target").split(":")
            tv.position, tv.since = int(h) * 3600 + int(m) * 60 + int(s), time.time()
            tv.seeks.append(tv.position)
        elif action == "GetTransportInfo":
            out = f"<CurrentTransportState>{tv.state}</CurrentTransportState>"
        elif action == "GetPositionInfo":
            out = f"<TrackDuration>{clock(tv.duration)}</TrackDuration><RelTime>{clock(tv.now())}</RelTime>"
        elif action == "GetVolume":
            out = f"<CurrentVolume>{tv.volume}</CurrentVolume>"
        elif action == "GetMute":
            out = f"<CurrentMute>{tv.muted}</CurrentMute>"
        elif action == "SetVolume":
            tv.volume = int(value("DesiredVolume"))
        elif action == "SetMute":
            tv.muted = int(value("DesiredMute"))
        self.answer(200, f"<u:{action}Response>{out}</u:{action}Response>")

    def answer(self, code, inner):
        data = f"<s:Envelope><s:Body>{inner}</s:Body></s:Envelope>".encode()
        self.send_response(code)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


def service(action, extra=""):
    shell(f"am start-foreground-service -n {PACKAGE}/.CastService -a com.pixelcast.{action} {extra}")


def cast(*names):
    uris = ",".join(f"file://{FILES}/{n}" for n in names)
    service("CAST", f"--esal uris {uris} --esal mimes {','.join(['video/mp4'] * len(names))} "
                    f"--esal titles {','.join(n.split('.')[0] for n in names)} --esal subtitleUris file://{FILES}/s.srt "
                    f"--es controlUrl http://10.0.2.2:8200/av --es renderingUrl http://10.0.2.2:8200/rc --es tvName PretendTV")


def fetch(headers=None):
    """What the TV would download, through adb because the emulator's network is private."""
    url = urllib.parse.urlparse(tv.uri)
    adb("forward", "tcp:18200", f"tcp:{url.port}")
    c = http.client.HTTPConnection("127.0.0.1", 18200, timeout=20)
    c.request("GET", url.path, headers=headers or {})
    r = c.getresponse()
    return r.status, dict(r.getheaders()), r.read()


def small_download():
    """An update is a small download: the speech library travels compressed."""
    size = os.path.getsize(sys.argv[1]) / 1e6
    with zipfile.ZipFile(sys.argv[1]) as apk:
        loose = [i.filename for i in apk.infolist()
                 if i.filename.startswith("lib/") and i.file_size > 100_000 and i.compress_type == zipfile.ZIP_STORED]
    if loose or size > 15:
        raise CheckFailed(f"the update is {size:.1f} MB; not compressed: {loose}")
    ok(f"the update is {size:.1f} MB")


def starts():
    """release build starts, asks for what it needs, and Back stays inside the app"""
    small_download()
    install(sys.argv[1], PACKAGE)
    shell(f"am start -W -n {PACKAGE}/.MainActivity")
    time.sleep(4)
    alive(PACKAGE)
    screenshot("1-first-start")
    shell(f"am force-stop {PACKAGE}")
    for permission in ("POST_NOTIFICATIONS", "ACCESS_LOCAL_NETWORK"):
        shell(f"pm grant {PACKAGE} android.permission.{permission}", check=False)
    if sdk() >= 37 and "ACCESS_LOCAL_NETWORK: granted=true" not in shell(f"dumpsys package {PACKAGE}"):
        raise CheckFailed("local network permission is not requested by the app")
    cold_start_baseline(shell, PACKAGE, OUT)
    launch(PACKAGE, ".MainActivity")
    see("Nothing chosen yet")
    see("No TVs found", 60)
    capture_layout(adb, shell, PACKAGE, OUT, "2-home", ["Video or song", "Nothing chosen yet", "Choose", "TV", "Find TVs", "Home", "Settings", "Quit"], ("Home", "PixelCast"))
    tap("Settings", last=True)
    see("Continue where you left off")
    # Prove the new full-row switch calls the existing stored setting twice.
    # This is a disposable CI emulator and the original value is restored.
    become_root()
    tap("Continue where you left off")
    wait_for("shared settings switch persists off", lambda:
        'name="resumeEnabled" value="false"' in shell(f"cat /data/data/{PACKAGE}/shared_prefs/pixelcast.xml", check=False))
    tap("Continue where you left off")
    wait_for("shared settings switch restores on", lambda:
        'name="resumeEnabled" value="true"' in shell(f"cat /data/data/{PACKAGE}/shared_prefs/pixelcast.xml", check=False))
    capture_layout(adb, shell, PACKAGE, OUT, "3-settings", ["Casting", "Continue where you left off", "Subtitles", "App information", "About & updates", "Home", "Settings", "Quit"], ("Settings", "PixelCast"))
    shell("cmd uimode night yes; settings put system font_scale 1.3")
    try:
        time.sleep(4)
        see("Continue where you left off")
        capture_layout(adb, shell, PACKAGE, OUT, "3-dark-large-settings", ["Casting", "Continue where you left off", "Subtitles", "Home", "Settings", "Quit"], ("Settings", "PixelCast"))
        tap("Home", last=True)
        see("Nothing chosen yet")
        capture_layout(adb, shell, PACKAGE, OUT, "3-dark-large-home", ["Home", "Settings", "Quit", "Video or song", "Nothing chosen yet", "Choose"], ("Home", "PixelCast"))
        tap("Settings", last=True)
        see("Continue where you left off")
    finally:
        shell("settings put system font_scale 1.0; cmd uimode night no")
        time.sleep(4)

    # These are the actual enabled settings switches, not a test-only color view.
    def capture_system_palette(name, expected):
        evidence = control_pixels(adb("exec-out", "screencap", binary=True), expected)
        see("Continue where you left off")
        capture_layout(adb, shell, PACKAGE, OUT, name, ["Casting", "Continue where you left off", "Home", "Settings", "Quit"], ("Settings", "PixelCast"))
        if name.endswith("-dark"):
            evidence["neutral"] = neutral_frame(adb("exec-out", "screencap", binary=True))
        return evidence
    inspect_palettes(shell, capture_system_palette)
    see("Continue where you left off")
    for _ in range(3):
        if "About & updates" in texts(): break
        shell("input swipe 540 1600 540 600 350")
    tap("About & updates")
    time.sleep(3)
    shell("input swipe 540 500 540 1700 300")
    see("Installed", 30)
    see("1.0 (build 10)", 30)
    if "Experimental updates" not in texts():
        shell("input swipe 540 1700 540 700 300")
    see("Experimental updates", 30)
    screenshot("4-updates")
    shell("cmd uimode night yes")
    try:
        time.sleep(4)
        shell("input swipe 540 500 540 1700 300")
        # A public metadata check may be offline/rate-limited. Verify the
        # real Idle or Available status surface with its actual primary action
        # rather than claiming the network fetch succeeded.
        wait_for("visible update status and primary action", lambda:
            "New update available" in texts() or "Check for updates" in texts(), timeout=45)
        available = "New update available" in texts()
        hero_label, cta_label = ("New update available","Download update") if available else ("Check for updates","Check for updates")
        see(cta_label, 30)
        capture_layout(adb, shell, PACKAGE, OUT, "4-dark-updates",
                       [hero_label, cta_label, "Installed"], ("About & updates", "PixelCast"))
        role = "system_primary_dark" if sdk() >= 34 else "system_accent1_200"
        primary = parse_argb(shell(f"cmd overlay lookup android android:color/{role}"))
        evidence = updater_hero_frame(adb("exec-out", "screencap", binary=True),
                                      shell("cat /sdcard/reliability.xml"), PACKAGE, primary, hero_label, cta_label)
        evidence["phase"] = "available" if available else "idle"
        record(OUT, "4-dark-updates-neutral-hero", evidence)
        ok(f"Actual neutral updater hero and system primary CTA verified: {evidence}")
    finally:
        shell("cmd uimode night no")
        time.sleep(4)
    back()
    see("Continue where you left off")
    back()
    see("Nothing chosen yet")


def casts(require_native=True):
    """a file and its subtitles reach the TV, whatever Range the TV sends"""
    become_root()
    shell(f"mkdir -p {FILES}")
    for name, size in (("one.mp4", 300_000), ("two.mp4", 5_000)):
        fixture = os.path.join(OUT, "..", "fixture-" + name)
        with open(fixture, "wb") as f:
            f.write(random.Random(size + 73).randbytes(size))
        adb("push", fixture, f"{FILES}/{name}")
    shell(f"printf '1\\n00:00:01,000 --> 00:00:02,000\\nD\\351j\\340 vu\\n' > {FILES}/s.srt")
    label_app_fixtures(shell, PACKAGE, [FILES, f"{FILES}/one.mp4", f"{FILES}/two.mp4", f"{FILES}/s.srt"])
    cast("one.mp4", "two.mp4")
    see("Playing on PretendTV")
    see("1 of 2")
    capture_layout(adb, shell, PACKAGE, OUT, "5-casting", ["Playing on PretendTV", "Back 10 seconds", "Pause", "Forward 10 seconds", "Stop casting"], ("Home", "PixelCast"))
    status, headers, full = fetch()
    if (status, len(full)) != (200, 300_000):
        raise CheckFailed(f"full file: {status}, {len(full)} bytes")
    for header, start, end in (("bytes=299990-", 299990, 299999),
                               ("bytes=-10", 299990, 299999),
                               ("BYTES = 10 - 19", 10, 19),
                               ("bytes=299990-99999999999999999999999", 299990, 299999)):
        status, headers, body = fetch({"Range": header})
        if (status, headers.get("Content-Range"), body) != (
                206, f"bytes {start}-{end}/300000", full[start:end + 1]):
            raise CheckFailed(f"incorrect range response {header}: {status}, {headers}")
    for header in ("bytes=99999999999999999999999-", "bytes=-0", "bytes=5-4"):
        status, headers, body = fetch({"Range": header})
        if (status, headers.get("Content-Range"), body) != (416, "bytes */300000", b""):
            raise CheckFailed(f"invalid range response {header}: {status}, {headers}")
    for header in ("items=0-5", "bytes=1-2,3-4", "bytes=-"):
        status, _, body = fetch({"Range": header})
        if (status, body) != (200, full):
            raise CheckFailed(f"malformed range no longer ignored: {header}, {status}")
    if require_native and "native range parser used" not in adb("logcat", "-d", "-s", "RustHttpRange:I", "*:S"):
        raise CheckFailed("release build did not execute the Rust native range parser")
    ok("file served whole and in part, invalid ranges refused")
    url = urllib.parse.urlparse(tv.uri)
    # Reuse the established adb forward from fetch(), now with a measured identical workload.
    compare_http(shell, OUT, PACKAGE, 18200, url.path, {}, full,
                 "candidate" if require_native else "stable")
    if require_native:
        ok("actual Rust JNI range parsing verified")
    subtitle = re.search(r"<sec:CaptionInfoEx[^>]*>(.*?)<", tv.metadata).group(1)
    media, tv.uri = tv.uri, subtitle
    _, _, body = fetch()
    tv.uri = media
    if "Déjà vu" not in body.decode("utf-8"):
        raise CheckFailed(f"subtitles are not UTF-8: {body!r}")
    ok("old Windows subtitles arrive as UTF-8")
    alive(PACKAGE)


def stable_reference():
    """Install and actually start the published signed stable; run the same HTTP workload."""
    apk = stable_apk("PixelCast", sys.argv[1], OUT)
    install(apk, PACKAGE)
    verify_reference_version(shell, PACKAGE, OUT)
    for permission in ("POST_NOTIFICATIONS", "ACCESS_LOCAL_NETWORK"):
        shell(f"pm grant {PACKAGE} android.permission.{permission}", check=False)
    launch(PACKAGE, ".MainActivity")
    see("Nothing chosen yet")
    casts(require_native=False)
    tap("Quit", last=True)
    assert_quit(shell, PACKAGE, ("CastService", "SubtitleService"),
                extra=lambda: not awake() and tv.state == "STOPPED")
    ok("published signed stable started and served synthetic media")
    launch(PACKAGE, ".MainActivity")


def plays_from(position):
    """The TV jumps there. A real one gets there by playing, so wait until the app has noticed."""
    tv.position, tv.since = position, time.time()
    began = time.time()
    looks = lambda: [round(at - began, 1) for at, action in tv.log if action == "GetPositionInfo" and at > began]
    try:
        wait_for("the app follows the TV", lambda: len(looks()) >= 3, 11, 0.5)
    finally:
        print("  asked for the place after", looks(), "s; before that",
              [(round(at - began, 1), action) for at, action in tv.log if at <= began][-9:])


def moves_on():
    """the queue plays on by itself, and a refused command isn't shown as done"""
    tv.refuse = "Pause"
    tap("Pause")
    see("TV didn't accept pause")
    tv.refuse = ""
    first = tv.uri
    plays_from(HOUR - 12)
    tv.set("STOPPED", 0)
    see("2 of 2")
    wait_for("the TV got the second file", lambda: tv.uri != first and tv.state == "PLAYING")
    screenshot("6-second-file")


def resumes():
    """stopping on the TV remote keeps the place, now and next time"""
    plays_from(1200)
    tv.set("STOPPED", 0)
    see("Stopped on the TV")
    tv.seeks.clear()
    tap("Play")
    wait_for("the TV jumped back to the saved place", lambda: any(1195 <= s <= 1215 for s in tv.seeks))
    tap("Stop casting")
    see("Nothing chosen yet")
    wait_for("the service ended", lambda: "CastService" not in shell(f"dumpsys activity services {PACKAGE}"), 20)
    tv.seeks.clear()
    cast("two.mp4")
    wait_for("a new cast continues there too", lambda: any(1195 <= s <= 1215 for s in tv.seeks))


def recovers():
    """a cast right after Stop survives, and a TV that vanishes and returns is picked up again"""
    service("STOP")
    cast("one.mp4")
    see("Playing on PretendTV")
    time.sleep(3)
    if "CastService" not in shell(f"dumpsys activity services {PACKAGE}"):
        raise CheckFailed("Stop ended the cast that was started after it")
    tv.refuse = "GetTransportInfo"
    see("Lost connection to PretendTV", 60)
    tv.refuse = ""
    see("Playing on PretendTV", 30)


def awake():
    """Whether the cast keeps the phone from sleeping right now."""
    return bool(re.search(r"PARTIAL_WAKE_LOCK\s+'PixelCast:cast'", shell("dumpsys power")))


def expect(name, good):
    if not good:
        raise CheckFailed(name)
    ok(name)


def goes_on_at(place):
    wait_for(f"the TV plays on at {clock(place)}", lambda: tv.state == "PLAYING" and any(abs(s - place) <= 15 for s in tv.seeks))
    wait_for("the phone stays awake for it", awake, 10)


def play_from_notification():
    """The way a person does it: wake the phone, open the notifications, press Play there."""
    shell("input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard; cmd statusbar expand-notifications", check=False)
    time.sleep(3)
    screenshot("5b-paused-notification")
    see("Paused on PretendTV")
    try:
        for _ in range(3):  # its buttons show once it is unfolded
            if "Play" in texts():
                break
            tap("Expand", last=True, timeout=5)
        print("  notifications:", texts())
        tap("Play", timeout=10)
        wait_for("the TV was asked to play", lambda: tv.state == "PLAYING", 10)
    except CheckFailed as error:
        # System screens differ between Android versions. The same request, as the notification's button sends it.
        print("  not pressed on the screen:", error)
        shell(f"am startservice -n {PACKAGE}/.CastService -a com.pixelcast.PLAY")
    finally:
        shell("cmd statusbar collapse", check=False)


def rests():
    """a paused cast lets the phone sleep, and Play goes on from the same place"""
    plays_from(2400)
    expect("the phone stays awake while the TV plays", awake())
    file = tv.uri

    tap("Pause")
    see("Paused")
    tv.seeks.clear()
    time.sleep(20)
    expect("a short pause changes nothing", awake() and tv.uri == file)
    tap("Play")
    wait_for("the TV plays again", lambda: tv.state == "PLAYING")

    time.sleep(5)
    tap("Pause")
    see("Paused")
    began, place = time.time(), tv.now()
    shell("input keyevent KEYCODE_SLEEP; dumpsys battery unplug")
    try:
        time.sleep(240)
        expect("still awake after 4 minutes", awake())
        wait_for("the phone may sleep", lambda: not awake(), 100, 2)
        print(f"  let go after {time.time() - began:.0f} s")
        fetch({"Range": "bytes=0-99999"})
        wait_for("the TV reading the file wakes it", awake, 5, 0.5)
        wait_for("it was only filling its buffer: asleep again", lambda: not awake(), 100, 2)
        print(shell("dumpsys deviceidle force-idle", check=False).strip())
        time.sleep(max(0, 660 - (time.time() - began)))
        service_now = shell(f"dumpsys activity services {PACKAGE}")
        print(shell(f"logcat -d -s ActivityManager | grep {PACKAGE} | tail -12", check=False).strip())
        expect("Android has not ended the paused cast", "CastService" in service_now and "isForeground=true" in service_now)
        looks = [at for at, action in tv.log if action == "GetPositionInfo" and at > time.time() - 120]
        print(f"  paused for {time.time() - began:.0f} s, asked the TV {len(looks)} times in the last 2 minutes; service:",
              re.findall(r"isForeground=.*", service_now))
        expect("hardly asks the TV anything", len(looks) <= 6)
        record(OUT, "paused-cast-baseline", {"paused_s": time.time() - began,
               "position_queries_last_120_s": len(looks), "wakelock_held_at_rest": awake(),
               "note": "Emulator service and network wake proxy, not battery drain"})
        tv.seeks.clear()
        play_from_notification()
        wait_for("Play after 11 minutes", lambda: tv.state == "PLAYING", 30)
        expect("same file, same place", tv.uri == file and abs(tv.now() - place) < 15)
        wait_for("the phone stays awake for it", awake, 10)
        record(OUT, "cast-resume-baseline", {"resume_position_error_s": abs(tv.now() - place),
               "same_file": tv.uri == file, "tv_playing": tv.state == "PLAYING"})
    finally:
        shell("dumpsys deviceidle unforce; dumpsys battery reset; input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard", check=False)
    time.sleep(3)
    launch(PACKAGE, ".MainActivity")
    see("Playing on PretendTV")

    place = tv.now()
    tv.set("STOPPED", 0)
    see("Stopped on the TV")
    wait_for("a stop on the TV lets the phone sleep", lambda: not awake(), 10)
    tv.seeks.clear()
    tv.set("PLAYING", 0)
    fetch()
    goes_on_at(place)  # started again with the TV remote

    time.sleep(3)
    place = tv.now()
    reading = threading.Event()
    def reads_on():
        while not reading.is_set():
            try:
                fetch({"Range": "bytes=0-999"})
            except (OSError, http.client.HTTPException):
                pass
            time.sleep(0.05)
    reader = threading.Thread(target=reads_on, daemon=True)
    reader.start()
    try:
        tv.set("STOPPED", 0)
        see("Stopped on the TV")
        time.sleep(2)
        tv.seeks.clear()
        expect("a TV that reads on while the phone lets go keeps it awake", all((awake(), time.sleep(0.3))[0] for _ in range(6)))
        tv.set("PLAYING", 0)
        goes_on_at(place)
    finally:
        reading.set()
        reader.join(10)

    time.sleep(3)
    place = tv.now()
    tv.set("NO_MEDIA_PRESENT", 0)
    tv.forgot = True
    see("Stopped on the TV")
    tv.seeks.clear()
    tap("Play")
    wait_for("the TV got the file again", lambda: tv.uri != file)
    goes_on_at(place)

    time.sleep(3)
    place = tv.now()
    tv.set("STOPPED", 0)
    see("Stopped on the TV")
    tv.refuse = "everything"
    tap("Play")
    see("Couldn't play on PretendTV", 60)
    wait_for("nothing kept awake for a TV that is off", lambda: not awake(), 10)
    tv.refuse = ""
    tv.seeks.clear()
    tap("Play")
    goes_on_at(place)

    tap("Stop casting")
    see("Nothing chosen yet")
    wait_for("Stop lets go of everything", lambda: not awake() and "CastService" not in shell(f"dumpsys activity services {PACKAGE}"), 20)


def says_it_ended():
    """if Android ends the cast by itself, the phone says so, and nothing pretends to be playing"""
    cast("one.mp4")
    see("Playing on PretendTV")
    shell(f"am stopservice -n {PACKAGE}/.CastService", check=False)  # says 255 although it did
    see("Nothing chosen yet")
    wait_for("the Play button is gone", lambda: "Stop casting" not in texts(), 10)
    wait_for("the phone says the cast ended", lambda: "The cast to PretendTV has ended" in shell("dumpsys notification --noredact"), 10)
    expect("as a message of its own", f"{PACKAGE}|2|" in shell("cmd notification list"))
    expect("and may sleep", not awake())
    cast("one.mp4")
    see("Playing on PretendTV")
    wait_for("a new cast takes the message away", lambda: f"{PACKAGE}|2|" not in shell("cmd notification list"), 10)


def listens():
    """subtitles are written from a video's own sound, on the phone, and reach the TV"""
    service("STOP")
    work = os.environ.get("RUNNER_TEMP", "/tmp")
    # A person reading numbers: "one zero zero zero one, nine oh two one oh, zero one eight zero three".
    urllib.request.urlretrieve("https://raw.githubusercontent.com/alphacep/vosk-api/master/python/example/test.wav", f"{work}/speech.wav")
    subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=15",
                    "-i", f"{work}/speech.wav", "-af", "adelay=3000:all=1,apad=pad_dur=2,aresample=48000", "-ac", "2",
                    "-t", "14", "-pix_fmt", "yuv420p", "-c:a", "aac", f"{work}/talk.mp4"], check=True)
    adb("push", f"{work}/talk.mp4", f"{FILES}/talk.mp4")
    # Never restorecon recursively here: app-private synthetic fixtures can keep the old
    # stable installation's category after the signed-stable -> candidate reinstall.
    label_app_fixtures(shell, PACKAGE, [f"{FILES}/talk.mp4"])
    share = (f"am start -W -n {PACKAGE}/.MainActivity -a android.intent.action.SEND -t video/mp4 "
             f"--eu android.intent.extra.STREAM file://{FILES}/talk.mp4")
    shell(share)
    tap("Make subtitles from the sound")
    see("Which language is spoken?")
    see("40 MB")
    screenshot("9-language")
    tap("Download and make")
    screenshot("10-making")
    see("Subtitles made on this phone", 300)
    if "actual Rust integer PCM resampler used" not in adb("logcat", "-d", "-s", "SpeechPcm:I", "*:S"):
        raise CheckFailed("release subtitle recognition did not execute Rust PCM conversion")
    ok("actual Rust PCM conversion while recognizing speech verified")
    if "actual Rust subtitle segmentation used" not in adb("logcat", "-d", "-s", "SpeechPcm:I", "*:S"):
        raise CheckFailed("release subtitle recognition did not execute Rust subtitle segmentation")
    ok("actual Rust word-to-cue segmentation verified")
    screenshot("11-made")
    srt = shell(f"cat {FILES}/subtitles/*.srt")
    print(srt)
    print(re.findall(r"SUBTITLES_MADE.*", adb("logcat", "-d", "-s", "SubtitleService:I")))
    words = srt.lower()
    if sum(w in words for w in ("one", "zero", "eight", "three")) < 4:  # it mishears the middle
        raise CheckFailed("the spoken numbers are not in the subtitles")
    if not re.search(r"00:00:0[34],\d+ -->", srt):
        raise CheckFailed("the first subtitle is not at the time the person starts speaking")
    ok("the words and their times are right")
    shell("svc wifi disable; svc data disable")
    try:
        # From now on by itself, and without internet.
        tap("Settings", last=True)
        tap("Make subtitles by itself")
        capture_layout(adb, shell, PACKAGE, OUT, "12-subtitle-settings", ["Subtitles", "Make subtitles by itself", "Downloaded language", "Remove", "Home", "Settings", "Quit"], ("Settings", "PixelCast"))
        back()
        subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-i", f"{work}/talk.mp4", "-c:v", "copy",
                        "-c:a", "aac", "-ar", "44100", f"{work}/again.mp4"], check=True)
        adb("push", f"{work}/again.mp4", f"{FILES}/again.mp4")
        label_app_fixtures(shell, PACKAGE, [f"{FILES}/again.mp4"])
        shell(share.replace("talk.mp4", "again.mp4"))
        see("Subtitles made on this phone", 120)
        wait_for("the work has ended", lambda: "SubtitleService" not in shell(f"dumpsys activity services {PACKAGE}"), 20)
        if "actual Rust fractional PCM resampler used" not in adb("logcat", "-d", "-s", "SpeechPcm:I", "*:S"):
            raise CheckFailed("44.1 kHz release recognition did not execute Rust fractional PCM")
        ok("actual Rust fractional PCM conversion while recognizing offline 44.1 kHz speech verified")
        if "actual Rust direct PCM buffer used" not in adb("logcat", "-d", "-s", "SpeechPcm:I", "*:S"):
            raise CheckFailed("real decoder direct PCM path not exercised")
        ok("actual Rust direct PCM decoder buffer verified")
    finally:
        shell("svc wifi enable; svc data enable")


def looks():
    """dark mode and landscape"""
    shell("cmd uimode night yes")
    time.sleep(3)
    screenshot("7-dark")
    shell("cmd uimode night no; settings put system accelerometer_rotation 0; settings put system user_rotation 1")
    time.sleep(3)
    screenshot("8-landscape")
    shell("settings put system user_rotation 0")
    time.sleep(2)


def quits():
    """Quit during a synthetic cast stops the TV, foreground service and wakelock."""
    cast("one.mp4")
    see("Playing on PretendTV")
    wait_for("cast is actively holding its lock", awake)
    tap("Quit", last=True)
    assert_quit(shell, PACKAGE, ("CastService", "SubtitleService"),
                extra=lambda: not awake() and tv.state == "STOPPED")
    markers = adb("logcat", "-d", "-s", "CastNative:I", "*:S")
    for marker in ("Rust TV session reducer used", "Rust paused rest reducer used", "Rust UPnP response parser used"):
        if marker not in markers:
            raise CheckFailed(f"Actual signed cast state path not exercised: {marker}")
        ok(marker)


if __name__ == "__main__":
    server = ThreadingHTTPServer(("0.0.0.0", 8200), Control)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    run(PACKAGE, [stable_reference, starts, casts, moves_on, resumes, recovers, rests, says_it_ended, listens, looks], final_check=quits)
