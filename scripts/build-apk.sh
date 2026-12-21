#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds the Android app (app/) into build/apk/idroid.apk with the SDK's command line
# tools (no Gradle). The app carries ikernel (build/android/ikernel, scripts/build.sh) as
# a native library: the one place in a package an app may execute a file from.
# Debuggable, so that run-as can put the firmware into its data directory.
set -e
cd "$(dirname "$0")/.."
SDK="${ANDROID_HOME:-$HOME/dev/env/android-sdk}"
BT="$SDK/build-tools/$(ls "$SDK/build-tools" | sort -V | tail -1)"
JAR="$SDK/platforms/android-36/android.jar"
O=build/apk
# Commit counts can shrink when backporting from an integration branch. Use the
# Pad release version in both a checkout and a source archive; allow explicit dev overrides.
. ./app/version.conf
VERSION_NAME="${VERSION_NAME:-$PAD_VERSION_NAME}"
VERSION_CODE="${VERSION_CODE:-$PAD_VERSION_CODE}"
GPU_ARTIFACTS="${IDROID_GPU_ARTIFACTS:-build/gpu}"
KS=build/debug.keystore
# Developer builds may omit optional components. A Pad release must not silently
# lose hardware rendering, sound, camera, or its existing upgrade signature.
if [ "${IDROID_RELEASE:-0}" = 1 ]; then
  for required in "$KS" build/android/ikernel \
    "$GPU_ARTIFACTS/host/bin/gpu-host" "$GPU_ARTIFACTS/host/lib/libreims_vgpu.so" \
    "$GPU_ARTIFACTS/host/bin/reims-vgpu-compile" \
    "$GPU_ARTIFACTS/bundle/reims-graphics.bundle/reims-graphics" \
    "$GPU_ARTIFACTS/bundle/reims-graphics.bundle/Info.plist" \
    build/camera/ISP.mediacapture build/guest-audio/iDroidAudio.driver/iDroidAudio \
    build/guest-audio/iDroidAudio.driver/Info.plist; do
    if [ ! -s "$required" ]; then
      echo "build-apk.sh: release requires $required" >&2
      exit 1
    fi
  done
  command -v go >/dev/null || { echo 'build-apk.sh: release requires Go for firmware preparation' >&2; exit 1; }
fi
rm -rf "$O" && mkdir -p "$O/classes" "$O/dex" "$O/gen"
"$BT/aapt2" compile --dir app/res -o "$O/res.zip"
"$BT/aapt2" link --debug-mode --rename-manifest-package dev.idroid.mini8lab -o "$O/base.apk" -I "$JAR" --manifest app/AndroidManifest.xml --java "$O/gen" \
  --version-code "${VERSION_CODE:-3}" --version-name "${VERSION_NAME:-0.3}" "$O/res.zip"
scripts/build-pad-camera.sh
mkdir -p "$O/assets/pad-camera"
cp -R build/guest-camera/Payload "$O/assets/pad-camera/"
shasum -a 256 build/guest-camera/Payload/PadCamera.app/PadCamera | cut -d' ' -f1 > "$O/assets/pad-camera.sha256"
(cd "$O" && zip -qr base.apk assets/pad-camera assets/pad-camera.sha256)
javac --release 8 -Xlint:-options -cp "$JAR" -d "$O/classes" $(find app/src "$O/gen" -name '*.java')
"$BT/d8" --lib "$JAR" --min-api 26 --output "$O/dex" $(find "$O/classes" -name '*.class')
(cd "$O/dex" && zip -q -j ../base.apk classes.dex)
mkdir -p "$O/lib/arm64-v8a"
cp build/android/ikernel "$O/lib/arm64-v8a/libikernel.so"
# The display link's two native pieces: the app's library and the relay a host of another user
# runs as the app's (tools/display-relay.c), a program named as a library so that it is unpacked.
NDK="${ANDROID_NDK:-$SDK/ndk/29.0.14206865}"
CC="$NDK/toolchains/llvm/prebuilt/$(ls "$NDK/toolchains/llvm/prebuilt" | head -1)/bin/aarch64-linux-android29-clang"
"$CC" -O2 -Wall -Wextra -shared -fPIC -o "$O/lib/arm64-v8a/libidroidpanel.so" app/jni/display.c \
  -landroid -lnativewindow -llog -ldl
"$CC" -O2 -Wall -Wextra -fPIE -pie -o "$O/lib/arm64-v8a/libidroidrelay.so" tools/display-relay.c
(cd "$O" && zip -q base.apk lib/arm64-v8a/libikernel.so lib/arm64-v8a/libidroidpanel.so lib/arm64-v8a/libidroidrelay.so)
# Hardware rendering, where it is built (scripts/build-gpu.sh; gpu/README.md): the GPU's
# host, its library and the library's compile helper, programs named as libraries like
# ikernel, without their debug information; and iOS's side, the Metal bundle, as assets
# the app puts into the root (app/src/.../Gpu.java).
if [ -f "$GPU_ARTIFACTS"/host/bin/gpu-host ] && [ -d "$GPU_ARTIFACTS"/bundle/reims-graphics.bundle ]; then
  STRIP="$(dirname "$CC")/llvm-strip"
  "$STRIP" -o "$O/lib/arm64-v8a/libgpuhost.so" "$GPU_ARTIFACTS"/host/bin/gpu-host
  "$STRIP" -o "$O/lib/arm64-v8a/libreims_vgpu.so" "$GPU_ARTIFACTS"/host/lib/libreims_vgpu.so
  "$STRIP" -o "$O/lib/arm64-v8a/libreims_vgpu_compile.so" "$GPU_ARTIFACTS"/host/bin/reims-vgpu-compile
  mkdir -p "$O/assets/gpu"
  cp -R "$GPU_ARTIFACTS"/bundle/reims-graphics.bundle "$O/assets/gpu/"
  # The watch's (build-gpu.sh bundle), where it is built.
  if [ -d "$GPU_ARTIFACTS"/bundle-watch/reims-graphics.bundle ]; then
    mkdir -p "$O/assets/gpu-watch"
    cp -R "$GPU_ARTIFACTS"/bundle-watch/reims-graphics.bundle "$O/assets/gpu-watch/"
  fi
  (cd "$O" && zip -q -r base.apk lib/arm64-v8a/libgpuhost.so lib/arm64-v8a/libreims_vgpu.so \
    lib/arm64-v8a/libreims_vgpu_compile.so assets/gpu $([ -d assets/gpu-watch ] && echo assets/gpu-watch))
  # Turnip and what loads it (scripts/build-gpu.sh driver), which the host takes where the
  # device's own driver is below the floor (app/src/.../Gpu.java), with their licenses.
  if [ -f build/gpu/driver/libvulkan_freedreno.so ]; then
    cp build/gpu/driver/*.so "$O/lib/arm64-v8a/"
    DRIVER_LIBS="$(cd build/gpu/driver && ls *.so | sed 's|^|lib/arm64-v8a/|')"
    (cd "$O" && zip -q base.apk $DRIVER_LIBS)
  else
    echo "build-apk.sh: no build/gpu/driver: no Turnip where the device's driver is below the floor"
  fi
else
  echo "build-apk.sh: no build/gpu: the app will draw on the CPU"
fi
# The firmware's preparation on the device (tools/fwprep, Go with cgo for LZFSE): what the
# app's first-run guide runs after the download (app/src/.../FirmwareInstall.java).
if command -v go >/dev/null; then
  scripts/build-fwprep.sh android
  cp build/android/fwprep "$O/lib/arm64-v8a/libfwprep.so"
  (cd "$O" && zip -q base.apk lib/arm64-v8a/libfwprep.so)
  # The licenses of what it links, Go's and the modules' (the module cache writes a capital
  # as "!" and the small letter), for the settings' license page (SettingsActivity).
  MODS="$(go env GOMODCACHE)"
  mkdir -p "$O/assets"
  {
    echo "== Go $(go env GOVERSION)"
    go_lic=""
    for cand in "$(go env GOROOT)/LICENSE" "$(go env GOROOT)/../LICENSE" /usr/share/licenses/golang/LICENSE /usr/share/doc/golang/copyright; do
      if [ -f "$cand" ]; then go_lic="$cand"; break; fi
    done
    if [ -n "$go_lic" ]; then cat "$go_lic"; else echo "(Go BSD-3-Clause license: https://go.dev/LICENSE)"; fi
    echo
    go version -m build/android/fwprep | awk '$1 == "dep" { print $2, $3 }' | while read -r mod ver; do
      dir="$MODS/$(echo "$mod" | sed 's/[A-Z]/!&/g' | tr 'A-Z' 'a-z')@$ver"
      lic="$(ls "$dir"/LICENSE* "$dir"/LICENCE* "$dir"/COPYING* "$dir"/UNLICENSE* 2>/dev/null | head -1)"
      echo "== $mod $ver"
      if [ -n "$lic" ]; then cat "$lic"; else echo "(no license file: https://pkg.go.dev/$mod@$ver)"; fi
      echo
    done
  } > "$O/assets/NOTICES.txt"
  (cd "$O" && zip -q base.apk assets/NOTICES.txt)
else
  echo "build-apk.sh: no Go: the app cannot prepare a downloaded firmware"
fi
# The licenses of Turnip and libadrenotools, where the package carries them (above).
if [ -f "$O/lib/arm64-v8a/libvulkan_freedreno.so" ]; then
  mkdir -p "$O/assets"
  cat build/gpu/driver/LICENSES.txt >> "$O/assets/NOTICES.txt"
  (cd "$O" && zip -q base.apk assets/NOTICES.txt)
fi
if [ -f build/camera/ISP.mediacapture ]; then
  mkdir -p "$O/assets/camera"
  cp build/camera/ISP.mediacapture "$O/assets/camera/"
  (cd "$O" && zip -q base.apk assets/camera/ISP.mediacapture)
else
  echo "build-apk.sh: no build/camera/ISP.mediacapture: guest camera unavailable"
fi
# The speaker's driver (scripts/build-audio.sh), which the app puts into the root at every boot
# (app/src/.../GuestFiles.java).
if [ -f build/guest-audio/iDroidAudio.driver/iDroidAudio ]; then
  mkdir -p "$O/assets/audio"
  cp -R build/guest-audio/iDroidAudio.driver "$O/assets/audio/"
  (cd "$O" && zip -q -r base.apk assets/audio)
else
  echo "build-apk.sh: no build/guest-audio: iOS will have no sound device"
fi

# GuestFiles installs the bundled daemons in /usr/libexec and registers their jobs.
scripts/build-installer.sh
scripts/build-dns.sh
mkdir -p "$O/assets/daemons"
for daemon in build/guest-installer/idroid-installd build/guest-dns/idroid-dns; do
  if [ -f "$daemon" ]; then
    cp "$daemon" "$O/assets/daemons/"
  else
    echo "build-apk.sh: no $daemon"
  fi
done
(cd "$O" && zip -q -r base.apk assets/daemons)
# The app's own license, for the settings' license page.
mkdir -p "$O/assets" && cp LICENSE "$O/assets/LICENSE"
(cd "$O" && zip -q base.apk assets/LICENSE)
"$BT/zipalign" -f 4 "$O/base.apk" "$O/aligned.apk"
# One signing key for every build, so a new build installs over the last one.
[ -f "$KS" ] || keytool -genkeypair -keystore "$KS" -storepass android -keypass android -alias debug -keyalg RSA \
  -keysize 2048 -validity 10000 -dname "CN=iDroid debug" >/dev/null 2>&1
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android --out "$O/idroid.apk" "$O/aligned.apk"
if [ "${IDROID_RELEASE:-0}" = 1 ]; then
  "$BT/apksigner" verify --print-certs "$O/idroid.apk" > "$O/signer.txt"
  signer=$(sed -n 's/^Signer #1 certificate SHA-256 digest: //p' "$O/signer.txt")
  if [ "$signer" != "$PAD_SIGNER_SHA256" ]; then
    rm -f "$O/idroid.apk"
    echo 'build-apk.sh: signing certificate does not match existing Pad releases' >&2
    exit 1
  fi
fi
ls -l "$O/idroid.apk"
echo "build-apk.sh: version $VERSION_NAME ($VERSION_CODE)"
