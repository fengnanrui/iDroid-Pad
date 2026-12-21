# Mini 8 0.6.167：触控阻塞与启动重复工作

基于 `43766401` / 0.6.166。2026-12-22 读取上游远端，HEAD 仍为
[`40914818`](https://github.com/tiann/iDroid/commit/409148180bd899feae6a7394d98bbe96addc552f)。
本轮补选遗漏的适用改动，集中审查启动资源安装、GPU 就绪等待、显示锁、输入队列和连接退役。
不是全量合并主仓，也没有运行平板或模拟器测试。

## 发现、修复与证据

| 路径 | 原有问题 | 处理及验证 |
| --- | --- | --- |
| 触控与画布 | `lockHardwareCanvas` 和 `unlockCanvasAndPost` 持有触控坐标也要用的状态锁，画布等待会阻塞触控 | 把这两次等待移出状态锁，保留独立绘制锁。提取生产 draw 方法的离线阻塞检查：0.6.166 在获取画布阶段失败，本版获取和提交阶段均通过 |
| 软件帧与 GPU 交接 | 缩短状态锁范围后，需要保证画布提交前 bitmap 不被下一帧修改 | bitmap 写入与画布提交共用绘制锁，等待后重查 GPU 是否接管。离线并发检查验证 CPU 路径只复制一次、GPU 接管时不复制、触控锁可用 |
| 输入发送队列 | 高频传感器排在触控前面；滑动时每个触控样本创建新缓冲 | 触控、按键和方向事件优先于普通传感器；最多缓存 8 个普通传感器样本；复用最多 32 个已序列化触控条目和时间戳缓冲，不等待下一帧再发 |
| 输入时间戳 | 优先级重排不能复用“入队时”的全局时间戳，否则传感器与触控可能串用时间 | 按实际发送顺序生成 TIME 包。离线测试覆盖多指、相同和不同时间、显式 TIME(0)、重连、分批发送及复用前后字节一致 |
| 连接生命周期 | 读操作在 stop 后返回，仍可能交付旧画面/电源状态；写失败后读端可能仍等待 | 每次读完包头或像素后重查 running，停止时清队列；写失败只关闭该批次所属 socket，促使读端重连 |
| 启动组件安装 | APK 和组件未变时，每次冷启动仍解压 GPU、音频等组件并读取完整目标文件比较 | 使用主仓 BundleAssets 记录 APK、目标、文件长度/mtime 及完整清单。首次或失配时完整校验，后续未变时跳过解压及内容读取；缺失文件、截断记录和权限变化仍恢复 |
| GPU 就绪等待 | 固定 100 ms 轮询可能推迟对已就绪进程的响应 | 采用 8 ms 起步、逐步退避至 100 ms 的等待，保留 15 秒上限；只有进程仍存活且本次日志就绪才成功 |
| 音频与触控调度 | 写入线程使用普通优先级，在竞争时更容易延后 | 适配主仓音频、触控线程优先级；系统拒绝时安全保留原优先级，没有调整设备频率或全局调度设置 |

新组件记录只用于 APK 自带组件，不用于固件镜像或用户文档。记录保存在应用私有的
`bundle-stamps`，没有移动或清除固件。Mini 相机应用的一次性暂存仍不写长期记录。
元数据快速路径不是逐次内容校验：若手工修改文件并刻意保持长度和 mtime 不变，应删除
对应组件记录后重新校验。该机制不替代 APK 签名或固件完整性验证。

## 来源与适配范围

| 上游提交 | 本轮采用部分 |
| --- | --- |
| [`e7504c2d`](https://github.com/tiann/iDroid/commit/e7504c2d) | 输入优先队列、按线序生成 TIME；保留 Pad 当前 TCP 协议和手势 |
| [`5f38e138`](https://github.com/tiann/iDroid/commit/5f38e138) | 复用触控条目及时间戳；没有改 GPU worker 或 GPU 二进制 |
| [`ead95465`](https://github.com/tiann/iDroid/commit/ead95465) | 丢弃退役连接迟到的读取结果 |
| [`e55bb2a5`](https://github.com/tiann/iDroid/commit/e55bb2a5) | 软件 bitmap 的提交期所有权及 GPU 接管复查 |
| [`c0918841`](https://github.com/tiann/iDroid/commit/c0918841) | Java 音频、触控线程优先级；不改内核线程 |
| [`68306cc7`](https://github.com/tiann/iDroid/commit/68306cc7) | BundleAssets、组件记录和权限恢复；适配 Pad 的稳定资源目录 |
| [`c7c80b96`](https://github.com/tiann/iDroid/commit/c7c80b96) | BootWait 与 GPU 就绪等待；不引入 GPU snapshot 或其他内核改动 |

画布等待的锁范围参考当前主仓的 SurfaceHolder 处理方式，按 Pad 的现有 Surface 尺寸、
屏幕填充和旋转逻辑修正，没有引入 macOS 外屏、缩放或其他输入协议。

## 验证

```sh
scripts/test-pad-hotpaths.sh
scripts/build.sh
IDROID_RELEASE=1 IDROID_GPU_ARTIFACTS=/path/to/compatible/gpu scripts/build-apk.sh
```

- 离线 JVM 的 PanelOutbox、BundleAssets、BootWait、PanelGeometry 检查通过。
- 两项提取生产方法的并发检查通过：软件帧交接、画布获取/提交时的触控锁可用性。
  使用模拟画布等待，不是 Android SurfaceFlinger 或实际 iPadOS 帧率测量。
- 内核构建检查、APK 编译、脚本语法及 diff 检查通过。
- 原签名验证、ZIP 完整性和包内容核对通过。旧版 28 个 assets/lib 文件全部保留，
  11 个 GPU 文件和 ikernel 字节不变；fwprep、安装守护进程为同源码重新构建。
- `Device.java`、`Kernel.java`、固件下载/安装、内核、fwprep、guest/GPU 源码、图标及
  启动动画均与 0.6.166 一致。`GuestFiles` 只改 APK 自带组件的复制路径。
- 发布提交跳过自动全量 CI，仅使用本轮明确执行的离线检查和构建结果；CI 定义未关闭。

## 覆盖安装与边界

包名 `dev.idroid.mini8lab`，versionName `0.6.167`，versionCode **367**。
保持原签名，可以覆盖相同签名的旧版；**不要先卸载或清除数据**。
正常已有 Mini 8 系统不需要重新下载固件，0.6.166 的旧 root 保护仍保留。

APK：`PadWindow-Mini8-0.6.167-arm64.apk`，18,992,977 字节。

SHA-256：`3b8c8c79c233f8dc2d45f63205bd5e7ba4db18b00463bd2858b2b9110d85532c`

签名证书 SHA-256：`4be7c23a84d41b5081f06ff9c34fb0444a9759e51cb86dd13e8a3fe76ac2fa06`

按要求未进行实机测试，也未进行模拟器安装或启动。离线检查证明上述队列、组件恢复及锁
行为，不能证明实际启动缩短多少秒或达到 120 FPS。第一次升级仍需完整组件校验；跳过重复
解压主要作用于之后组件未变化的启动。拍照界面的 JPEG 主线程工作、实际 GPU 帧耗时、桌面
重启和应用兼容性仍是后续运行分析的范围，本版不宣称所有卡顿已经消除。
