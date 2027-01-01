#!/usr/bin/env python3
"""Verify the pinned ARNE JNI entry set and 16 KB Android ELF alignment."""
import struct
import sys
import zipfile

ABIS = {"armeabi-v7a": (1, 40), "arm64-v8a": (2, 183), "x86_64": (2, 62)}
LIBS = ("libn2k02_network_jni.so", "libn2k02_networkcore_lan.so", "libn2k02_speech_pcm.so", "libn2k02_updater_metadata.so")
UPDATER_EXPORT = b"Java_dev_n2k02_updater_NativeMetadataScanner_nativeScan"


def verify_elf(data, abi):
    cls, machine = ABIS[abi]
    if len(data) < 64 or data[:6] != b"\x7fELF" + bytes([cls, 1]):
        raise ValueError(f"{abi}: invalid ELF class or byte order")
    if struct.unpack_from("<H", data, 18)[0] != machine:
        raise ValueError(f"{abi}: wrong ELF machine")
    if cls == 2:
        phoff = struct.unpack_from("<Q", data, 32)[0]
        phentsize, phnum = struct.unpack_from("<HH", data, 54)
        fmt = "<IIQQQQQQ"
    else:
        phoff = struct.unpack_from("<I", data, 28)[0]
        phentsize, phnum = struct.unpack_from("<HH", data, 42)
        fmt = "<IIIIIIII"
    if (phentsize < struct.calcsize(fmt) or not phnum
            or phoff + phentsize * phnum > len(data)):
        raise ValueError(f"{abi}: invalid program headers")
    count = 0
    for index in range(phnum):
        values = struct.unpack_from(fmt, data, phoff + index * phentsize)
        if values[0] != 1:  # PT_LOAD
            continue
        count += 1
        off, va, align = (values[2], values[3], values[7]) if cls == 2 else (
            values[1], values[2], values[7])
        if align < 16384 or align & (align - 1) or off % align != va % align:
            raise ValueError(f"{abi}: PT_LOAD is not 16 KB aligned")
    if not count:
        raise ValueError(f"{abi}: no PT_LOAD segment")


def verify_apk(path):
    expected = {f"lib/{abi}/{lib}" for abi in ABIS for lib in LIBS}
    with zipfile.ZipFile(path) as apk:
        entries = [n for n in apk.namelist() if n.rsplit("/", 1)[-1] in LIBS]
        if any(n.endswith("/libn2k02_http_range.so") for n in apk.namelist()):
            raise ValueError("Obsolete duplicate range parser in APK")
        if set(entries) != expected or len(entries) != len(expected):
            raise ValueError(f"Wrong ARNE JNI entries: {entries}")
        for abi in ABIS:
            for lib in LIBS:
                data = apk.read(f"lib/{abi}/{lib}")
                verify_elf(data, abi)
                if lib == "libn2k02_updater_metadata.so" and UPDATER_EXPORT not in data:
                    raise ValueError(f"{abi}: Rust updater metadata JNI export missing")
    print("ARNE JNI: exact existing three ABIs for regular Core, optional LAN, speech PCM and Rust updater metadata; all ELFs 16 KB aligned")


if __name__ == "__main__":
    verify_apk(sys.argv[1])
