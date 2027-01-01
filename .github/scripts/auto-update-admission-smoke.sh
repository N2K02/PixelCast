#!/usr/bin/env bash
set -euo pipefail
pkg="$1"
sdk="${ANDROID_HOME:-$ANDROID_SDK_ROOT}"
bt=$(ls -d "$sdk"/build-tools/* | sort -V | tail -1)
platform=$(find "$sdk/platforms" -name android.jar | sort -V | tail -1)
out="$RUNNER_TEMP/update-admission-probe"
mkdir -p "$out/classes" "$out/dex"
cat > "$out/AndroidManifest.xml" <<EOF
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="dev.n2k02.updateprobe">
<uses-sdk android:minSdkVersion="26" android:targetSdkVersion="34"/>
<application android:label="CI Update admission probe"/>
<instrumentation android:name=".UpdateProbe" android:targetPackage="$pkg"/>
</manifest>
EOF
javac -source 8 -target 8 -cp "$platform" -d "$out/classes" .github/scripts/UpdateProbe.java
"$bt/d8" --lib "$platform" --output "$out/dex" "$out/classes/dev/n2k02/updateprobe/UpdateProbe.class"
"$bt/aapt2" link -I "$platform" --manifest "$out/AndroidManifest.xml" -o "$out/probe.zip"
(cd "$out/dex"; zip -q "$out/probe.zip" classes.dex)
"$bt/zipalign" -f 4 "$out/probe.zip" "$out/probe-aligned.apk"
"$bt/apksigner" sign --ks "$RUNNER_TEMP/check.p12" --ks-pass pass:android --out "$out/probe.apk" "$out/probe-aligned.apk"
"$bt/apksigner" verify "$out/probe.apk"
adb install -r "$out/probe.apk"
adb shell am instrument -w -r dev.n2k02.updateprobe/.UpdateProbe | tee "$out/result.txt"
grep -q 'Verified production automatic-update admission:' "$out/result.txt"
grep -q 'INSTRUMENTATION_CODE: -1' "$out/result.txt"
cp "$out/result.txt" "${CHECK_OUT:-$RUNNER_TEMP/emulator-out}/update-admission.txt"
