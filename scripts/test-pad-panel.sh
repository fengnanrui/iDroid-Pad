#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Build a separate Android test app containing the production panel, never firmware.
# --run requires an explicit emulator serial; the Mini package and data are untouched.
set -eu
cd "$(dirname "$0")/.."
SDK=${ANDROID_HOME:?set ANDROID_HOME}
BT="$SDK/build-tools/$(ls "$SDK/build-tools" | sort -V | tail -1)"
JAR="$SDK/platforms/android-36/android.jar"
NDK=${ANDROID_NDK:-$SDK/ndk/29.0.14206865}
BIN="$NDK/toolchains/llvm/prebuilt/$(ls "$NDK/toolchains/llvm/prebuilt" | head -1)/bin"
O=build/pad-panel-test
mkdir -p "$O/geometry"
javac --release 8 -d "$O/geometry" app/src/dev/idroid/panel/PanelGeometry.java tests/host/PanelGeometryTest.java
java -cp "$O/geometry" dev.idroid.panel.PanelGeometryTest
mkdir -p "$O/classes" "$O/gen" "$O/dex" "$O/lib/arm64-v8a"
"$BT/aapt2" compile --dir app/res -o "$O/res.zip"
"$BT/aapt2" link --debug-mode --custom-package dev.idroid.panel -o "$O/base.apk" -I "$JAR" \
  --manifest tests/android/pad-panel/AndroidManifest.xml --java "$O/gen" "$O/res.zip"
find app/src tests/android/pad-panel "$O/gen" -name '*.java' > "$O/java.args"
javac --release 8 -cp "$JAR" -d "$O/classes" "@$O/java.args"
find "$O/classes" -name '*.class' > "$O/dex.args"
"$BT/d8" --lib "$JAR" --min-api 26 --output "$O/dex" "@$O/dex.args"
"$BIN/aarch64-linux-android29-clang" -O2 -Wall -Wextra -shared -fPIC \
  app/jni/display.c -o "$O/lib/arm64-v8a/libidroidpanel.so" -landroid -llog -ldl
"$BIN/clang++" --target=aarch64-linux-android33 -std=gnu++20 -O2 -static -fno-exceptions -fno-rtti \
  tests/host/socktest.cpp kernel/bsd_net.cpp kernel/shm.cpp kernel/darwin.cpp -o "$O/socktest"
(cd "$O/dex" && zip -q -j ../base.apk classes.dex)
(cd "$O" && zip -q base.apk lib/arm64-v8a/libidroidpanel.so)
"$BT/zipalign" -f 4 "$O/base.apk" "$O/aligned.apk"
if [ ! -f "$O/test.keystore" ]; then
  keytool -genkeypair -keystore "$O/test.keystore" -storepass android -keypass android \
    -alias androiddebugkey -dname 'CN=Pad Panel Tests' -keyalg RSA -validity 10000 >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$O/test.keystore" --ks-pass pass:android \
  --out "$O/checks.apk" "$O/aligned.apk"
"$BT/apksigner" verify "$O/checks.apk"
if [ "${1:-}" = --run ]; then
  case "${ANDROID_SERIAL:-}" in emulator-*) ;; *) echo 'Set ANDROID_SERIAL to the test emulator' >&2; exit 1;; esac
  ADB="$SDK/platform-tools/adb"
  "$ADB" -s "$ANDROID_SERIAL" install -r "$O/checks.apk"
  "$ADB" -s "$ANDROID_SERIAL" shell am instrument -w \
    dev.idroid.padchecks/dev.idroid.panel.PanelChecks | tee "$O/instrumentation.log"
  grep -q 'PASS .* production panel checks' "$O/instrumentation.log"
  "$ADB" -s "$ANDROID_SERIAL" push "$O/socktest" /data/local/tmp/pad-network-socktest
  "$ADB" -s "$ANDROID_SERIAL" shell /data/local/tmp/pad-network-socktest | tee "$O/socktest.log"
  grep -q 'socktest: all ok' "$O/socktest.log"
fi
