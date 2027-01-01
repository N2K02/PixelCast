#!/usr/bin/env python3
"""Speech PCM Rust/NDK cross-build. pin both tools in the Gradle/CI contract; no unpinned cargo plugin."""
import os
import platform
import shutil
import subprocess
import sys
from pathlib import Path

RUST_ROOT = Path(__file__).resolve().parent
NDK_VERSION = "28.2.13676358"
JNI_SYMBOLS = ("Java_com_movietogether_app_watch_SpeechPcm_convertNative", "Java_com_pixelcast_app_SpeechPcm_convertNative",
               "Java_com_movietogether_app_watch_SpeechPcm_groupNative", "Java_com_pixelcast_app_SpeechPcm_groupNative",
               "Java_com_movietogether_app_watch_SpeechPcm_fractionalNative", "Java_com_pixelcast_app_SpeechPcm_fractionalNative",
               "Java_com_movietogether_app_watch_SpeechPcm_directNative", "Java_com_pixelcast_app_SpeechPcm_directNative",
               "Java_com_pixelcast_app_CastNative_pollNative", "Java_com_pixelcast_app_CastNative_policyNative", "Java_com_pixelcast_app_CastNative_tagNative")
ABI = {
    "arm64-v8a": ("aarch64-linux-android", "aarch64-linux-android26"),
    "armeabi-v7a": ("armv7-linux-androideabi", "armv7a-linux-androideabi26"),
    "x86_64": ("x86_64-linux-android", "x86_64-linux-android26"),
}

def main():
    if len(sys.argv) != 2:
        raise SystemExit("Usage: build-android.py OUTPUT_JNILIBS")
    output = Path(sys.argv[1]).resolve()
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not sdk:
        raise SystemExit("Set ANDROID_HOME or ANDROID_SDK_ROOT; install the pinned NDK.")
    ndk = Path(sdk) / "ndk" / NDK_VERSION
    system = platform.system()
    host = {"Linux": "linux-x86_64", "Darwin": "darwin-x86_64", "Windows": "windows-x86_64"}.get(system)
    if host is None:
        raise SystemExit(f"Unsupported NDK build host {system}")
    bin_dir = ndk / "toolchains" / "llvm" / "prebuilt" / host / "bin"
    extension = ".cmd" if system == "Windows" else ""
    readelf = bin_dir / ("llvm-readelf.exe" if system == "Windows" else "llvm-readelf")
    target_dir = output.parent / "cargo-android"
    for abi, (target, clang_prefix) in ABI.items():
        clang = bin_dir / (clang_prefix + "-clang" + extension)
        if not clang.is_file():
            raise SystemExit(f"Missing pinned NDK compiler: {clang}")
        env = os.environ.copy()
        env["CARGO_TARGET_" + target.replace("-", "_").upper() + "_LINKER"] = str(clang)
        env["CARGO_TARGET_" + target.replace("-", "_").upper() + "_RUSTFLAGS"] = "-C link-arg=-Wl,--no-undefined -C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384"
        subprocess.run(["cargo", "build", "--locked", "--release", "--target", target,
                        "--target-dir", str(target_dir)], check=True, cwd=RUST_ROOT, env=env)
        binary = target_dir / target / "release" / "libn2k02_speech_pcm.so"
        elf = subprocess.check_output([str(readelf), "-lW", str(binary)], text=True)
        loads = [line.split()[-1] for line in elf.splitlines() if line.lstrip().startswith("LOAD ")]
        if not loads or any(int(align, 0) < 16384 for align in loads):
            raise SystemExit(f"{abi}: native load segments not 16 KiB aligned")
        symbols = subprocess.check_output([str(readelf), "--dyn-syms", "-W", str(binary)], text=True)
        for symbol in JNI_SYMBOLS:
            if not any(line.split() and line.split()[-1] == symbol and "GLOBAL DEFAULT" in line
                       for line in symbols.splitlines()):
                raise SystemExit(f"{abi}: missing exported Rust JNI symbol {symbol}")
        destination = output / abi / binary.name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(binary, destination)
        print(f"{abi}: Rust speech PCM library, {destination.stat().st_size} bytes, 16 KiB ELF alignment verified")

if __name__ == "__main__":
    main()
