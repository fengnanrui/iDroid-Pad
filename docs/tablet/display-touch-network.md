# 显示、触控与网络专项回移

平板基础为 `00186dce8ff0c279e0ab5230c5e2100d2118cf13`，上游来源固定到 `tiann/iDroid` 的 `d10d0d8f85891c18aad847f340c556b81d1fc6ad`。这是专项回移，不表示合入了主仓全部提交。

## 行为变化

- 在 Android 报告触控样本时立即请求发送，避免额外等待下一显示帧。普通平板触控不再查询只用于手表视角的原生状态。
- GPU 层完成首帧事务后才清除旧软件画面，同时释放软件图像的传输缓冲；软件绘制仍可恢复。保留原有锁，画布提交结束前不会复用正在显示的位图。
- 画面、GPU 图层和触控共用整数像素边界。分屏或视图尺寸变化后重新适配，保留 OPD2515 全屏显示与横竖屏坐标转换。
- 断连时取消旧连接的延迟重绘，迟到的回调不会消费新连接的重绘任务，也不会持续持有已移除的视图。
- 发布安卓默认网络、VPN 和 CLAT 的 IPv4 路由与 DNS 信息。避免重复网络回调因临时写入失败而丢失有效 DNS 列表。
- 在安卓解析器套接字不可访问时，使用应用发布的 DNS 服务器；启用 Private DNS 时保留其策略，不回退到明文查询。
- 路由仍在线但源地址变化时，通知所有 NECP 客户端重新评估连接。DNS 私有 UDP 端口暂不可用时自动重试，保留 DNS-SD 服务。

## 来源

五个网络提交保留上游作者与 `cherry picked from` 记录：`2c2d6f3d`、`fa90d860`、`7b0bd287`、`38f7bd92`、`b611f720`。

显示与触控实现按旧 Pad 接口适配自 `459dd8a3`（WaterT）、`24740f5c`、`5fac925d`、`0085c362`（DuyKhang）和 `99a5b4e0`（Windy）。`NetworkLink` 及网络回归来自固定上游版本；旧 Pad 没有新版 Wi-Fi UI 桥，因此没有调用该桥的刷新接口。网络记录仍采用原有 16 字节格式，旧内核读取默认路由标志；新增传输/费用标志不会被误读成另一种格式。

代码继续使用 GPL-3.0-or-later。没有加入固件、提取资源、签名凭据或第三方应用。

## 已验证

| 检查 | 结果 |
| --- | --- |
| 全部 Android Java 源码、资源与显示 JNI 编译 | 通过，使用 Android SDK 36 / NDK 29 |
| 生产 PanelView / PanelLink 的 Android 回放 | 44 项通过，Android 17 arm64 Pixel 8 Pro 模拟器 |
| 横竖屏和尺寸变化 | 检查 1001×701、701×1001、1600×2560、2560×1600，整数边界、居中及四种旋转的触控包 |
| 重连与缓冲生命周期 | 检查旧连接回调、断连取消、软件帧缓冲释放和恢复 |
| 网络发布回归 | 11 个测试通过，其中包含 21 个文件回放场景；涵盖 VPN、Private DNS、费用变化、重复发布、失败恢复 |
| 原生 socket / NECP 回归 | 模拟器通过，包括同一路由更换源地址、多个描述符、fork、关闭复用和 TCP 紧急数据 |
| DNS 启动失败恢复 | 通过，分别模拟连续 0–3 次端口绑定失败 |
| DNS 客体组件构建 | 通过 |

测试 APK 的包名是 `dev.idroid.padchecks`，只包含生产 Android 界面、显示 JNI 和测试代码，没有客体内核或固件。没有覆盖 `dev.idroid.mini8lab`，没有下载、搬移或删除原固件。原模拟器中 Mini 应用的保留数据测试文件 SHA-256 仍为 `e925e0e2c101bf8b6ed4b9201b68bbede7172a953ca6da0493951aba3bba7e81`；这不是实际固件盘的验收结果。

`Device.java`、固件安装/下载逻辑、`Kernel.java`、图标、`BootAnimation.java` 和生产包清单与平板基础一致。

原 OPD2515 平板没有连接。本次不宣称已验证真实 iPadOS 启动、Safari 在线浏览、硬件 GPU 交接画面、实际触控延迟、温度或稳定 120 FPS。专项修复随主分支的 0.6.164 APK 发布，覆盖安装的验证范围见[发布记录](release-0.6.164.md)。

## 复验

```sh
python3 -m unittest discover -s tests/host -p 'test_network_*.py' -v
python3 tests/host/test_dns_start.py
# 需要 Android SDK 36、NDK 29、Java 17；仅构建独立测试包与网络测试程序
ANDROID_HOME=/path/to/android-sdk scripts/test-pad-panel.sh
# 在明确指定的模拟器上运行，不操作原平板
ANDROID_HOME=/path/to/android-sdk ANDROID_SERIAL=emulator-5554 scripts/test-pad-panel.sh --run
```

仓库的 `Pad display and network checks` 工作流在主分支和本开发分支推送时执行上述主机回归和组件编译，不需要固件。
