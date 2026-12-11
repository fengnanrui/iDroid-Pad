#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Stage the matching GPU components from the upstream v0.3 APK into a new directory."""
import argparse
import hashlib
from pathlib import Path
from zipfile import ZipFile

DIGEST = 'e8e0abcc40bfe0822dad0cde993fae8ec86a0676eb906d167b61eb92451100e8'
FILES = {
    'lib/arm64-v8a/libgpuhost.so': 'host/bin/gpu-host',
    'lib/arm64-v8a/libreims_vgpu.so': 'host/lib/libreims_vgpu.so',
    'lib/arm64-v8a/libreims_vgpu_compile.so': 'host/bin/reims-vgpu-compile',
}
for name in ('Info.plist', 'reims-graphics', 'wire-version-3', '_CodeSignature/CodeResources'):
    FILES['assets/gpu/reims-graphics.bundle/' + name] = 'bundle/reims-graphics.bundle/' + name

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    if hashlib.sha256(args.apk.read_bytes()).hexdigest() != DIGEST:
        parser.error('expected the upstream v0.3 release APK')
    with ZipFile(args.apk) as apk:
        data = {dest: apk.read(src) for src, dest in FILES.items()}
    args.output.mkdir(parents=True, exist_ok=False)
    for name, contents in data.items():
        dest = args.output / name
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(contents)
    print(args.output.resolve())

if __name__ == '__main__':
    main()
