# iPhone 16 Pro、小米 17 Pro Max 与 NFC 标签读取

新装 iPhone 默认选用 iPhone 16 Pro 的 iOS 27.3.1（24C101）固件。设备树为 D93AP，原生支持灵动岛。三种 iPhone 共用一个安装位置，已有安装不会自动换机或升级。

## 安装前

1. 使用本分支的源码，按照[构建指南](building.md#building-the-apk)构建带 GPU 支持的 APK。打包前需要在装有 Xcode 的 Mac 上运行 `scripts/build-installer.sh` 以生成 NFC 组件。上游发布的 APK 不包含本分支的改动。
2. 在首次设置中选择 iPhone。在「设备检查」或「固件」页面选择「iPhone 机型」。已有未完成的下载时，先确认是否保留该下载。切换机型前请备份重要数据，卸载原应用会清除其数据。
3. 可以在线下载所需部分，也可以选用对应机型的本地 IPSW。首次本地安装仍可能需要联网。即使版本号相同，不同机型的镜像也不能混用。

| 机型 | 系统 | 在线下载 | 预留空间 | 本地镜像 |
| --- | --- | --- | --- | --- |
| iPhone 16 Pro | 27.3.1 · 24C101 | 12.17 GB | 53 GB | [iPhone17,1 · 13.08 GB](https://updates.cdn-apple.com/2026FallFCS/b43ae717-54e3-486d-a78d-82580daef75d/iPhone17,1_27.3.1_24C101_Restore.ipsw) |
| iPhone 18 Pro Max | 27.3.1 · 24C101 | 12.86 GB | 55 GB | [iPhone19,3 · 14.08 GB](https://updates.cdn-apple.com/2026FallFCS/0c005b40-e91c-4d78-a2d3-0f4a00b8c40e/iPhone19,2,iPhone19,3,iPhone19,7_27.3.1_24C101_Restore.ipsw) |
| iPhone 14 | 27.2.1 · 24B156 | 约 11 GB | 50 GB | [iPhone14,7 · 11.44 GB](https://updates.cdn-apple.com/2026FallFCS/c88fcdd7-5c0b-4f57-81f3-42fc081327fc/iPhone14,7_27.2.1_24B156_Restore.ipsw) |

## 小米 17 Pro Max

- **iPhone 16 Pro** 的屏幕为 1206 × 2622，默认显示灵动岛。在小米 17 Pro Max 上，用本地 24C101 镜像创建了数据卷，通过 Adreno 840 系统驱动进入 iOS 主屏幕。「设置 → 显示 → 界面大小 → 自动」和 3× 渲染对应 `1200x2608@3 island`。也可手动选择 iPhone 16 Pro 的 402 × 874 点预设。24C101 的 CPU 渲染和蓝牙仍未验证。
- **iPhone 18 Pro Max** 使用 `arm64e_x1`。实测 SM8850（HyperOS 4、Android 17）缺少 CSSC 和 PAuth_LR。系统解包成功后，创建虚拟数据卷的 `newfs_apfs` 在 `PACIBSPPC` 指令处收到 `SIGILL`。重新下载相同镜像无法解决此问题。
- **iPhone 14** 可作为兼容选项。固件使用刘海屏布局，可选择「设置 → 显示 → 灵动岛 → 始终显示」或「有实时活动时显示」，重启后生效。

### 卡顿和发热

保留系统 GPU 驱动、自动刷新率和 3× 渲染。「减少透明效果」默认关闭。首次启动时 iOS 在建立应用索引，图形驱动也要编译管线。先等主屏幕加载完成，保留应用数据和缓存，待手机降温后再复测。

这台小米的两次启动都使用 120 Hz 启动参数和完整透明效果。首次运行的日志记录了 909 次管线缓存未命中，首次使用时最长等待约 1.84 秒。第二次启动的日志里有 24 次未命中，最长等待约 4.8 毫秒。采样时长和后台任务不同，不能直接换算成性能提升比例。

第二次启动后在主屏幕左右往返滑动三次，GPU 主程序在四个完整日志周期内向安卓应用交付了 238 帧，耗时 4.04 秒，平均约 58.9 帧/秒。此时安卓温控为 0 级。120 Hz 是屏幕刷新率，不代表 iOS 每秒实际交付 120 帧。

## 在第三方应用中读取 NFC 标签

1. 在安卓系统打开 NFC 和读卡功能，解锁手机，让 iDroid 在前台全屏运行。
2. 在 iOS 里直接打开需要使用的应用，使用它自己的 NDEF 扫描功能。无需安装或打开助手。
3. 核对安卓弹窗中的应用标识，点「仅允许本次」，将写有 NDEF 消息的标签贴近手机 NFC 感应区。读取结果交回发起扫描的应用。
4. 扫描最长持续 60 秒。点「停止」、锁屏或切出应用会结束扫描。扫描期间，安卓非接触式支付可能暂时不可用。

此功能在 iDroid 运行时将 [Core NFC 的 NDEF 读取请求](architecture.md#nfc-tag-reading)转给安卓 NFC 硬件。应用须使用 `NFCNDEFReaderSession`，提供 NFC 使用说明，并保留签名中的应用标识和 NFC 读取权限。需要 `NFCTagReaderSession`、原始指令、后台感应、写卡、卡模拟或 Apple Pay 的功能目前不支持。助手里的「扫描 NFC 标签」仅供单独测试。

在小米 17 Pro Max 上的 24C101 环境中，[独立测试程序](../tests/ios/NfcAvailability.m)两次返回 `readingAvailable=yes`，均未打开助手。此测试只查询读卡器的可用性，不会启动扫描。真实应用读取实体标签的结果仍需验证。
