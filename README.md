# 平板视窗 · iDroid-Pad

平板视窗在 ARM64 安卓平板上运行 iPad mini 6 Wi-Fi 的 iPadOS。项目基于 [tiann/iDroid](https://github.com/tiann/iDroid)，独立维护平板显示、触控和固件适配。默认机型为 **iPad14,1（J310AP）**，固件版本为 **27.2.1（24B156）**。

## 安装和升级

- 本仓库目前没有标为稳定版的 Mini APK。可按[构建说明](docs/building.md)生成测试包；后续版本见[本仓库发布页](https://github.com/fengnanrui/iDroid-Pad/releases)。首次启动可从 Apple 下载所需的固件文件，或选取同机型、同版本的原始 IPSW。APK 和仓库都不包含 Apple 固件。
- 已安装「Mini 固件测试」的设备可直接覆盖安装同签名的平板版。保留 Android 包名 `dev.idroid.minilab`，以便继续使用原来的 Mini 固件、应用和数据。请勿卸载或清除存储。
- 旧 iPhone 固件版 `dev.idroid.tablet` 可以并存，使用独立磁盘。其镜像不自动转换为 iPadOS。只有旧版的设备需要单独准备一次 Mini 固件。

## 实机情况

OPD2515 已显示原生 iPad 桌面，时间和日期位于左上角，电量位于右上角。桌面曾因显示模式切换超时重启。稳定 120 FPS、普通应用联网、所有小组件与应用兼容性仍在验证中。详见[平板实测记录](docs/tablet/OPD2515.md)。

## 开发

[构建说明](docs/building.md) · [系统架构](docs/architecture.md) · [测试与调试](docs/development.md) · [已知问题](KNOWN-ISSUES.md) · [上游项目](https://github.com/tiann/iDroid)

## Legal

iDroid is an independent project, not affiliated with or endorsed by Apple or Google.
iOS and iPhone are trademarks of Apple Inc.; Android is a trademark of Google LLC.

This repository contains no firmware and no code of Apple's. `kernel/gen/` holds names of
system calls and MIG routines taken from the tables in Apple's open-source XNU;
`gpu/bundle/compat/` declares a few calls and records as those sources give them, and names
one class of the firmware's IOGPU framework, for the link.

The Android robot in the app's icon and boot picture is reproduced or modified from work
created and shared by Google and used according to terms described in the
[Creative Commons 3.0 Attribution License](https://creativecommons.org/licenses/by/3.0/).
The apple is the project's own drawing.

## License

Copyright (C) 2026 the iDroid authors (each commit's author, in the git history).

iDroid is free software: you can redistribute it and/or modify it under the terms of the
GNU General Public License as published by the Free Software Foundation, either version 3
of the License, or (at your option) any later version ([LICENSE](LICENSE)). It is
distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the
implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. Each source file
names its license on its first line (`SPDX-License-Identifier`).

As section 7(e) of the GPL allows, the license grants no rights under trademark law to the
name "iDroid" or to the project's picture: a changed version takes a name and an icon of its
own ([TRADEMARKS.md](TRADEMARKS.md)).

Other people's work in the repository and in the app stays under its own license:

- `gpu/patches/` holds changes to `reims-vgpu` and `metal2vulkan`, which are their authors'
  under the GNU GPL (version 2 or later) or LGPL (version 3 or later); the patches, and
  `gpu/bundle/compat/` that the bundle's build uses, carry those licenses
  (`GPL-2.0-or-later OR LGPL-3.0-or-later`). The app carries the two built from their
  sources at the commits `scripts/gpu-sources.sh` pins, with these patches.
- `tools/fwprep/aea/` is blacktop's, under the MIT license
  ([its LICENSE](tools/fwprep/aea/LICENSE)).

Contributions are under the license of the files they change, signed off under the
Developer Certificate of Origin: [CONTRIBUTING.md](CONTRIBUTING.md).
