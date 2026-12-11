#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
app=build/guest-camera/Payload/PadCamera.app
mkdir -p "$app"
cp guest/camera/Info.plist guest/camera/CameraIcon*.png "$app/"
xcrun -sdk iphoneos clang -arch arm64 -miphoneos-version-min=15.0 -fobjc-arc -O2 \
  -framework UIKit -framework Foundation -framework Photos guest/camera/PadCamera.m -o "$app/PadCamera"
codesign --force --sign - "$app"
