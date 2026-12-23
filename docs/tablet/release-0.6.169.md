# Mini 8 0.6.169 · 安卓界面对齐

以 [0.6.168](release-0.6.168.md) 为基础，按 [tiann/iDroid 的 fb800406](https://github.com/tiann/iDroid/tree/fb800406baf7944b5a0d299a708f3feee0126dfb) 适配安卓宿主界面。

- 首次引导、设置、搜索、外观、安装记录和弹窗采用主仓的界面组件。支持中英文、浅色、深色及跟随系统，Android 12 及以上可选动态配色。
- 桌面只保留一个启动图标。长按「平板视窗」图标 → 设置 → 应用与文件 → 安装 IPA，也可从安卓文件管理器打开 IPA。
- 引导默认使用 Mini 8。保留 iPadOS 27.2.1（24B8156）、本地 IPSW 导入、数据目录、手势及上一版的相机后台处理。
- 图标和启动画面使用主仓的绿黑配色，保留平板图形和独立应用名，遵循[上游标识说明](https://github.com/tiann/iDroid/blob/fb800406baf7944b5a0d299a708f3feee0126dfb/TRADEMARKS.md)。

## 适配范围

直接复用上游 GPL-3.0-or-later 的 Ui、Dialogs、ThemePrefs、ImmersiveMode 和 InstallHistory，逐文件比对一致。引导和设置接入 Pad 原有的固件准备、数据盘、安装器和更新地址。显示页提供外观设置，未移植 iPhone 灵动岛或手机分辨率选项。应用语言只控制安卓端。相机开关只控制客体摄像头连接，独立平板相机仍可用。

## 验证记录

- 发布构建、scripts/test-pad-hotpaths.sh 和 scripts/test-pad-panel.sh 通过。未运行完整上游 CI。
- 在同一台 Android 16 模拟器上对照上游 beta APK（0.12.0-46-gfb800406）。1200 × 1920 竖屏浅色模式下，中英文设置首页各有 15 项可见文字。每种语言有 12 项文字及边界一致，其余三项分别包含机型与固件、版本号、应用名。该检查只覆盖首页文字与布局。
- 检查了引导、长按图标进入设置、外观与语言切换、横屏搜索 IPA 并跳转、安装记录、关于和取消关机。模拟器没有载入客体，未安装 IPA，未测真实相机、帧率或启动速度。
- 与上一版公开包对比，28 项 assets 和 lib 条目均保留，11 项 GPU 文件和 libikernel.so 内容一致。重新构建的 libfwprep.so 和 idroid-installd 字节有变化。ZIP CRC 和 APK 签名验证通过。

同包名 `dev.idroid.mini8lab`、同签名，版本号 **369**。请直接覆盖同签名旧版，勿卸载或清除数据。已在 Android 16 隔离模拟器上从 0.6.168 覆盖升级，私有目录测试文件保留。未在实体平板上启动 iPadOS 或验证真实固件。

## 发布文件

- `PadWindow-Mini8-0.6.169-arm64.apk`，19052617 字节
- SHA-256 `00bb9eadb59485d4d4bb19b6424484f691309b9e03b9d28a9880e291a42cec79`
- 签名证书 SHA-256 `4be7c23a84d41b5081f06ff9c34fb0444a9759e51cb86dd13e8a3fe76ac2fa06`
