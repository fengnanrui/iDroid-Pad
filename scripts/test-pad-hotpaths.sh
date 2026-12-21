#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Offline JVM/host checks only; never connects to or modifies an Android device.
set -eu
cd "$(dirname "$0")/.."
out=build/host/pad-hotpaths
mkdir -p "$out"
javac --release 8 -Xlint:all -d "$out" \
  app/src/dev/idroid/panel/PanelOutbox.java tests/host/PanelOutboxTest.java \
  app/src/dev/idroid/panel/BundleAssets.java tests/host/BundleAssetsTest.java \
  app/src/dev/idroid/panel/BootWait.java tests/host/BootWaitTest.java \
  app/src/dev/idroid/panel/CapturePhoto.java tests/host/CapturePhotoTest.java \
  app/src/dev/idroid/panel/PanelGeometry.java tests/host/PanelGeometryTest.java
for check in PanelOutboxTest BundleAssetsTest BootWaitTest PanelGeometryTest CapturePhotoTest; do
  java -cp "$out" "dev.idroid.panel.$check"
  echo "$check: passed"
done
python3 tests/host/test_panel_fallback_publication.py
python3 tests/host/test_panel_canvas_wait.py
python3 tests/host/test_pad_lifecycle_input.py
