#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
set -eu
src=$(cd "$(dirname "$0")" && pwd)
out=${1:?specify an output directory}
mkdir -p "$out/Payload/PadCheck.app"
out=$(cd "$out" && pwd)
cp "$src/Info.plist" "$out/Payload/PadCheck.app/Info.plist"
xcrun -sdk iphoneos clang -arch arm64e -miphoneos-version-min=16.0 -fobjc-arc -framework UIKit -framework Foundation "$src/PadCheck.m" -o "$out/Payload/PadCheck.app/PadCheck"
codesign --force --sign - "$out/Payload/PadCheck.app"
(cd "$out" && zip -q -r -X PadCheck.ipa Payload)
