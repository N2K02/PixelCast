#!/usr/bin/env python3
"""Runs the release build of PixelCast against a pretend DLNA TV.

The TV below answers the same UPnP calls as a real one, so this covers what unit tests can't:
start-up of the shrunk build, permissions, casting, queue, resume, and recovery.
"""
import http.client
import os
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

from emulator import (CheckFailed, adb, alive, back, become_root, install, launch, ok, run, screenshot, sdk, see,
                      shell, tap, texts, wait_for)

PACKAGE = "com.pixelcast.app"
FILES = f"/data/data/{PACKAGE}/files"
HOUR = 3600


class Tv:
    state, position, duration, volume, muted = "NO_MEDIA_PRESENT", 0.0, HOUR, 20, 0
    uri, metadata, seeks, plays, refuse = "", "", [], 0, ""
    since = time.time()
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
        if action == tv.refuse:
            self.answer(500, "<errorCode>701</errorCode><errorDescription>Transition not available</errorDescription>")
            return
        tv.log.append((time.time(), action))
        value = lambda tag: unescape(re.search(f"<{tag}>(.*?)</{tag}>", body, re.S).group(1))
        out = ""
        if action == "SetAVTransportURI":
            tv.uri, tv.metadata = value("CurrentURI"), value("CurrentURIMetaData")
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
    launch(PACKAGE, ".MainActivity")
    see("Nothing chosen yet")
    see("No TVs found", 60)
    screenshot("2-home")
    tap("Settings", last=True)
    see("Continue where you left off")
    screenshot("3-settings")
    tap("About & updates")
    time.sleep(3)
    screenshot("4-updates")
    back()
    see("Continue where you left off")
    back()
    see("Nothing chosen yet")


def casts():
    """a file and its subtitles reach the TV, whatever Range the TV sends"""
    become_root()
    shell(f"mkdir -p {FILES}")
    for name, size in (("one.mp4", 300_000), ("two.mp4", 5_000)):
        shell(f"head -c {size} /dev/urandom > {FILES}/{name}")
    shell(f"printf '1\\n00:00:01,000 --> 00:00:02,000\\nD\\351j\\340 vu\\n' > {FILES}/s.srt")
    shell(f"chown -R $(stat -c %u:%g /data/data/{PACKAGE}) {FILES}; restorecon -R {FILES}", check=False)
    cast("one.mp4", "two.mp4")
    see("Playing on PretendTV")
    see("1 of 2")
    screenshot("5-casting")
    status, headers, body = fetch()
    if (status, len(body)) != (200, 300_000):
        raise CheckFailed(f"full file: {status}, {len(body)} bytes")
    status, headers, body = fetch({"Range": "bytes=299990-"})
    if (status, len(body), headers.get("Content-Range")) != (206, 10, "bytes 299990-299999/300000"):
        raise CheckFailed(f"range: {status} {headers}")
    status, _, _ = fetch({"Range": "bytes=99999999999999999999999-"})
    if status != 416:
        raise CheckFailed(f"absurd range: {status}")
    ok("file served whole, in part, and an absurd Range is refused")
    subtitle = re.search(r"<sec:CaptionInfoEx[^>]*>(.*?)<", tv.metadata).group(1)
    media, tv.uri = tv.uri, subtitle
    _, _, body = fetch()
    tv.uri = media
    if "Déjà vu" not in body.decode("utf-8"):
        raise CheckFailed(f"subtitles are not UTF-8: {body!r}")
    ok("old Windows subtitles arrive as UTF-8")
    alive(PACKAGE)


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
    shell(f"chown $(stat -c %u:%g /data/data/{PACKAGE}) {FILES}/talk.mp4; restorecon -R {FILES}", check=False)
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
        screenshot("12-subtitle-settings")
        back()
        shell(f"cp {FILES}/talk.mp4 {FILES}/again.mp4; chown $(stat -c %u:%g /data/data/{PACKAGE}) {FILES}/again.mp4; restorecon {FILES}/again.mp4")
        shell(share.replace("talk.mp4", "again.mp4"))
        see("Subtitles made on this phone", 120)
        wait_for("the work has ended", lambda: "SubtitleService" not in shell(f"dumpsys activity services {PACKAGE}"), 20)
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


if __name__ == "__main__":
    server = ThreadingHTTPServer(("0.0.0.0", 8200), Control)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    run(PACKAGE, [starts, casts, moves_on, resumes, recovers, listens, looks])
