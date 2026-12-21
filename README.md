# 平板视窗 · iDroid-Pad

平板视窗是面向 ARM64 安卓平板的 iPadOS 兼容性测试项目。项目基于 [tiann/iDroid](https://github.com/tiann/iDroid)，独立维护平板显示、触控和固件适配。默认测试机型为 **iPad mini（A20 Pro，Wi-Fi，iPad19,1 / J510AP）**，固件版本为 **iPadOS 27.2.1（24B8156）**。

**[下载 Mini 8 测试版 0.6.166](https://github.com/fengnanrui/iDroid-Pad/releases/tag/v0.6.166)** · [本轮整体审查与验证记录](docs/tablet/release-0.6.166.md) · [历史实机记录](docs/tablet/OPD2515.md) · [原生应用巡检](docs/tablet/native-apps.md)

## 0.6.166：系统数据保护、连接稳定性与生命周期修复

- 安装器遇到无法识别但仍存在的系统目录时停止重装，保留已有固件和数据；不再删除旧 root 后替换。
- 回移本地 socket 的单字节读取修复，避免相机、电量等连接断开或超时触发 Android JNI 异常。
- 传感器注册、取消和方向状态统一在专用线程处理，避免阻塞面板读取线程；保留 Mini 8 跟随平板屏幕旋转的逻辑。
- 相机旧请求的完成回调不会清空新请求；完成后继续处理排队请求，失败的取景会话及时释放。
- 修复命名信号量创建时的临时文件冲突、独占创建语义及名称截断；补齐诊断日志的长度边界处理。
- 发布构建要求原签名、GPU、音频和相机组件齐全，缺失时直接失败。

同包名、同签名，版本号为 **366**。Mini 8 固件型号、下载目录、数据目录、图标、启动动画和 11 个 GPU 文件保持不变。继续保留 0.6.165 的旋转几何、触控、网络与 DNS 修复。本轮按要求只做源码复核、编译、签名与 APK 完整性验证，**未运行回归、覆盖安装或实机测试**。

上游检查到 `40914818`，本轮额外适配 6 项上游提交；这是选择性回移，并非全量合入主仓。[本版审查记录](docs/tablet/release-0.6.166.md) · [0.6.165 验证记录](docs/tablet/release-0.6.165.md)

## 延续的 0.6.161 功能

- 在 iPadOS 中，从屏幕右侧上、中、下段向内划，或按安卓返回键，均可回到主屏幕。左侧手势留给应用内返回。Safari 前进请用工具栏。底部中间向上短划也可回主屏幕。OPD2515 上建议从距底边约 60–80 像素起划，贴边上滑会触发安卓主页。
- 修复 H.264 软件解码线程启动时的崩溃，优化视频解码指令，并把视频图层保留在平板画面中。实机播放本地 720 × 1280、30 FPS 视频时，24 秒的录屏中可识别全部 720 个源帧号。在线流媒体仍需单独测试。
- 同步[主仓截至 cf4c80a 的适用改动](https://github.com/tiann/iDroid/commit/cf4c80aaed5a51aac97ef56bc6b5b9d0578b37bf)，包括网络状态、定时器、GPU 资源回收和按需启动服务。保留平板的固件配置、横竖屏布局、相机入口和触控适配。
- 可以从安卓文件管理器打开未加密的 IPA，查看安装记录和注册结果。更新失败时安装器会尝试恢复旧版。请只安装可信应用。App Store 加密包无法直接安装。

## 安装和升级

1. 下载发布页的 `PadWindow-Mini8-0.6.166-arm64.apk`，可用同页的 `SHA256SUMS.txt` 核对文件。沿用旧版 GPU 组件和设备自带的 Vulkan 驱动，此包未内置 Turnip。0.6.166 已通过编译、签名和包完整性核对；本轮未做运行测试，不能视为新的实机验收。
2. 已有相同签名的 `dev.idroid.mini8lab` 请直接覆盖安装，保留固件和数据。若安卓提示签名冲突，请保留原应用，卸载或清除数据会删除应用私有目录。其他测试包的数据各自独立。
3. 首次启动可从 Apple 下载固件文件，或选取相同机型和版本的原始 IPSW。若旧环境缺少显示资源，引导页会提示补齐约 554 MB 的 ExclaveOS 组件。仓库和 APK 都不含 Apple 固件。

## 已知限制

本版为可调试的实验版本，适合在测试设备上使用。桌面可请求 120 Hz，尚未稳定达到 120 FPS。部分小组件仍可能显示占位内容，新闻、天气和测距仪在巡检中没有提供可用内容。部分应用退到后台后可能被系统结束。应用登录、付费服务和受保护视频均未验收。

## 跟进上游

[上游更新工作流](https://github.com/fengnanrui/iDroid-Pad/actions/workflows/sync-upstream.yml)每半小时检查一次主仓。新提交会生成合并候选或冲突清单，供平板实测后合入。工作流不直接改写平板分支，也不自动发布 APK。

## 开发

[构建说明](docs/building.md) · [系统架构](docs/architecture.md) · [测试与调试](docs/development.md) · [已知问题](KNOWN-ISSUES.md) · [上游项目](https://github.com/tiann/iDroid)

## Legal

iDroid is an independent project, not affiliated with or endorsed by Apple or Google.
iOS and iPhone are trademarks of Apple Inc.; Android is a trademark of Google LLC.

This repository contains no firmware and no code of Apple's. `kernel/gen/` holds names of
system calls and MIG routines taken from the tables in Apple's open-source XNU;
`gpu/bundle/compat/` declares a few calls and records as those sources give them, and names
one class of the firmware's IOGPU framework, for the link.

The Android robot in the upstream artwork is reproduced or modified from work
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
  sources at the commits `gpu/sources.lock` pins, with these patches.
- `tools/fwprep/aea/` is blacktop's, under the MIT license
  ([its LICENSE](tools/fwprep/aea/LICENSE)).

Contributions are under the license of the files they change, signed off under the
Developer Certificate of Origin: [CONTRIBUTING.md](CONTRIBUTING.md).
