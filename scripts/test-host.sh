#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds and runs the host-side tests (tests/host) on the device, or on this machine with
# IDROID_TARGET=local (scripts/device.sh). Only there may a build/host/ binary brought from
# another machine's build be run, where there is no NDK (it has none for arm64 Linux).
#   scripts/test-host.sh [build]    build: only builds (for another machine to run)
set -e
cd "$(dirname "$0")/.."
export ANDROID_SERIAL="${ANDROID_SERIAL:-emulator-5554}"
NDK="${ANDROID_NDK:-$HOME/dev/env/android-sdk/ndk/29.0.14206865}"
CXX="$(ls -d "$NDK"/toolchains/llvm/prebuilt/*/bin 2>/dev/null | head -1)/clang++"
TARGET="${IDROID_TARGET:-shell}"
case "$TARGET" in
  shell|app|local) ;;
  *) echo "IDROID_TARGET=$TARGET: shell, app or local" >&2; exit 1 ;;
esac
mkdir -p build/host
if [ -x "$CXX" ]; then
  "$CXX" --target=aarch64-linux-android33 -std=gnu++20 -O2 -static -fno-exceptions -fno-rtti \
    tests/host/socktest.cpp kernel/bsd_net.cpp kernel/shm.cpp kernel/darwin.cpp -o build/host/socktest
  "$CXX" --target=aarch64-linux-android33 -std=gnu++20 -O2 -static -fno-exceptions -fno-rtti \
    tests/host/cnttest.cpp -o build/host/cnttest
  "$CXX" --target=aarch64-linux-android33 -std=gnu++20 -O2 -static -fno-exceptions -fno-rtti \
    tests/host/machotest.cpp -o build/host/machotest
  "$CXX" --target=aarch64-linux-android33 -std=gnu++20 -O2 -static -fno-exceptions -fno-rtti \
    tests/host/msgtest.cpp kernel/ipc.cpp kernel/shm.cpp -o build/host/msgtest
  "$CXX" --target=aarch64-linux-android33 -std=gnu++20 -O2 -static -fno-exceptions -fno-rtti \
    tests/host/iokittest.cpp kernel/iokit.cpp kernel/path.cpp kernel/darwin.cpp kernel/shm.cpp kernel/log.cpp \
    -o build/host/iokittest
  "$CXX" --target=aarch64-linux-android33 -std=gnu++20 -O2 -static -fno-exceptions -fno-rtti \
    tests/host/waittest.cpp kernel/shm.cpp -o build/host/waittest
  # --gc-sections: the test calls into the kernel's own files, and drops what it does not.
  "$CXX" --target=aarch64-linux-android33 -std=gnu++20 -O2 -static -fno-exceptions -fno-rtti \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/locktest.cpp kernel/shm.cpp kernel/bsd_lock.cpp kernel/proc.cpp kernel/darwin.cpp \
    -o build/host/locktest
  "$CXX" --target=aarch64-linux-android33 -std=gnu++20 -O2 -static -fno-exceptions -fno-rtti \
    tests/host/pathtest.cpp kernel/path.cpp kernel/darwin.cpp -o build/host/pathtest
  "$CXX" --target=aarch64-linux-android33 -std=gnu++20 -O2 -static -fno-exceptions -fno-rtti \
    tests/host/fdtest.cpp kernel/bsd_fd.cpp kernel/darwin.cpp kernel/path.cpp -o build/host/fdtest
  "$CXX" --target=aarch64-linux-android33 -std=gnu++20 -O2 -static -fno-exceptions -fno-rtti \
    tests/host/stattest.cpp kernel/darwin.cpp kernel/path.cpp -o build/host/stattest
  "$CXX" --target=aarch64-linux-android33 -std=gnu++20 -O2 -static -fno-exceptions -fno-rtti \
    tests/host/xattrtest.cpp kernel/darwin.cpp kernel/path.cpp -o build/host/xattrtest
  "$CXX" --target=aarch64-linux-android33 -std=gnu++20 -O2 -static -fno-exceptions -fno-rtti \
    tests/host/signtest.cpp -o build/host/signtest
  "$CXX" --target=aarch64-linux-android33 -std=gnu++20 -O2 -static -fno-exceptions -fno-rtti -pthread \
    tests/host/framehinttest.cpp -ldl -o build/host/framehinttest
  "$CXX" --target=aarch64-linux-android33 -std=gnu++20 -O2 -static -fno-exceptions -fno-rtti \
    tests/host/iosurfacetest.cpp kernel/iosurface.cpp -o build/host/iosurfacetest
elif [ "$1" = build ] || [ "$TARGET" != local ]; then
  echo "test-host.sh: no NDK ($NDK)" >&2
  exit 1
elif [ ! -f build/host/locktest ] || [ ! -f build/host/pathtest ] || [ ! -f build/host/stattest ] ||
     [ ! -f build/host/socktest ] || [ ! -f build/host/cnttest ] || [ ! -f build/host/machotest ] || [ ! -f build/host/msgtest ] ||
     [ ! -f build/host/iokittest ] || [ ! -f build/host/waittest ]; then
  echo "test-host.sh: no NDK ($NDK) and no build/host binaries from another machine" >&2
  exit 1
fi
# fdtest and xattrtest need nothing of Android: without the NDK, this machine builds them.
if [ "$TARGET" = local ] && [ ! -x build/host/fdtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/fdtest.cpp kernel/bsd_fd.cpp kernel/darwin.cpp kernel/path.cpp -o build/host/fdtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/xattrtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/xattrtest.cpp kernel/darwin.cpp kernel/path.cpp -o build/host/xattrtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/signtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/signtest.cpp -o build/host/signtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/framehinttest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/framehinttest.cpp -o build/host/framehinttest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/iosurfacetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/iosurfacetest.cpp kernel/iosurface.cpp -o build/host/iosurfacetest
fi
[ "$1" = build ] && exit 0
if [ "$TARGET" = local ]; then
  . scripts/device.sh
  chmod 755 build/host/locktest build/host/socktest build/host/cnttest build/host/machotest build/host/waittest build/host/iokittest build/host/msgtest build/host/pathtest build/host/fdtest build/host/stattest build/host/xattrtest build/host/framehinttest build/host/iosurfacetest build/host/signtest
  build/host/pathtest
  build/host/fdtest
  build/host/stattest
  build/host/xattrtest
  build/host/signtest
  build/host/framehinttest
  build/host/iosurfacetest
  build/host/socktest
  build/host/cnttest
  build/host/machotest
  build/host/msgtest
  build/host/iokittest
  build/host/waittest
  exec build/host/locktest
fi
adb push -q build/host/locktest build/host/socktest build/host/cnttest build/host/machotest build/host/waittest build/host/iokittest build/host/msgtest build/host/pathtest build/host/fdtest build/host/stattest build/host/xattrtest build/host/framehinttest build/host/iosurfacetest build/host/signtest /data/local/tmp/idroid/ >/dev/null
adb shell /data/local/tmp/idroid/pathtest
adb shell /data/local/tmp/idroid/fdtest
adb shell /data/local/tmp/idroid/stattest
adb shell /data/local/tmp/idroid/xattrtest
adb shell /data/local/tmp/idroid/signtest
adb shell /data/local/tmp/idroid/framehinttest
adb shell /data/local/tmp/idroid/iosurfacetest
adb shell /data/local/tmp/idroid/socktest
adb shell /data/local/tmp/idroid/cnttest
adb shell /data/local/tmp/idroid/machotest
adb shell /data/local/tmp/idroid/msgtest
adb shell /data/local/tmp/idroid/iokittest
adb shell /data/local/tmp/idroid/waittest
adb shell /data/local/tmp/idroid/locktest
