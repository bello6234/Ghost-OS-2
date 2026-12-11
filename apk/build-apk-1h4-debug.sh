#!/data/data/com.termux/files/usr/bin/bash
# Phase 1H.4 UI Redesign Debuggable APK build (separate output from 1H.3.3).
set -euo pipefail
R="$(cd "$(dirname "$0")" && pwd)"
SDK=$HOME/android-sdk
JAR=$SDK/platforms/android-34/android.jar
B=$R/build-1h4-debug
OUT_APK=$R/GhostOS-runtime-1h4-debug.apk
rm -rf "$B"
mkdir -p "$B/classes" "$B/dex" "$B/mf"

# Manifest with debuggable=true
sed 's|android:allowBackup="false"|android:allowBackup="false" android:debuggable="true"|' "$R/AndroidManifest.xml" > "$B/mf/AndroidManifest.xml"

javac --release 8 -classpath "$JAR" -d "$B/classes" $(find "$R/src" -name '*.java')
d8 --min-api 29 --lib "$JAR" --output "$B/dex" $(find "$B/classes" -name '*.class')
aapt2 link -o "$B/unsigned.apk" -I "$JAR" --manifest "$B/mf/AndroidManifest.xml"
(cd "$B/dex" && zip -q -j "$B/unsigned.apk" classes.dex)
(cd "$B" && mkdir -p lib && cp -r "$R/jniLibs/arm64-v8a" lib/ && zip -q -r -X unsigned.apk lib)
zipalign -f -P 16 4 "$B/unsigned.apk" "$B/aligned.apk" 2>/dev/null || zipalign -f 4 "$B/unsigned.apk" "$B/aligned.apk"
apksigner sign --ks "$HOME/GhostOS/tools/ghostos-debug.keystore" --ks-pass pass:android --key-pass pass:android --out "$OUT_APK" "$B/aligned.apk"
apksigner verify "$OUT_APK" && echo "SIGNED_OK: $OUT_APK"
