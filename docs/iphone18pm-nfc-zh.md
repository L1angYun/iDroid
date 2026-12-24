# iPhone 18 Pro Max 与 NFC 标签读取

本分支为实验版。新装 iPhone 时默认使用 iOS 27.3.1（24C101）。同一份 IPSW 包含多个机型，安装程序选用 `iPhone19,3` 的 V64AP 设备树，原生分辨率为 1320 × 2868。

## 安装前

- 使用这个分支的源码，按照[构建指南](building.md#building-the-apk)构建带 GPU 支持的 APK。打包前需要在装有 Xcode 的 Mac 上运行 `scripts/build-installer.sh`，否则会缺少助手和 NFC 组件。上游发布的 APK 不含本分支的改动。
- 建议使用[已支持的 GPU](../KNOWN-ISSUES.md#gpu)，预留 55 GB 空间。新固件的共享缓存使用 `arm64e_x1`，需要处理器支持 CSSC 和 PAuth_LR。CPU 渲染和蓝牙在新机型上尚未验证。
- 固件页会在下载前检查处理器。如果不支持，可以手动点「改用 iPhone 14（iOS 27.2.1）」，该机型也能使用此分支的 NFC 读取功能。应用不会自动切换镜像。
- iPhone 14 和 iPhone 18 Pro Max 共用一个安装位置，已有系统不会自动升级。请先备份重要数据。自编译 APK 和上游 APK 的签名通常不同，直接卸载原应用会清除应用数据。
- 在首次设置中选择 iPhone。可在线下载所需部分（约 12.86 GB），也可选择[完整的 Apple IPSW](https://updates.cdn-apple.com/2026FallFCS/0c005b40-e91c-4d78-a2d3-0f4a00b8c40e/iPhone19,2,iPhone19,3,iPhone19,7_27.3.1_24C101_Restore.ipsw)（约 14.08 GB）。本地安装首次运行时仍可能需要联网。

## 小米 17 Pro Max

在一台搭载 SM8850 的小米 17 Pro Max（HyperOS 4、Android 17）上，原生指令测试分别返回 `CSSC=unsupported` 和 `PAuth_LR=unsupported`。使用完整的 24C101 IPSW 实测时，系统解包、共享缓存和设备识别均成功。创建虚拟数据卷时，固件的 `newfs_apfs` 进程在 `PACIBSPPC` 指令处收到 `SIGILL`，无法进入 iOS 桌面。重新下载相同的镜像无法解决此问题。

在这台设备上，可在设备检查页选择「改用 iPhone 14」。这会使用较早的 iOS 27.2.1 固件，保留 NFC 读取功能。iPhone 14 的灵动岛是可选的界面适配，固件本身使用刘海屏布局。

1200 × 2608 的全屏面板默认按自动宽度、3× 渲染。若保存过手动设置，可在 iDroid 中选择「设置 → 显示 → 界面大小 → 自动」。保留安卓导航栏或选择 2× 渲染时，应用会重新计算可用区域。系统驱动的 Adreno 840 已通过 GPU 初始化测试。实际帧率由系统和省电设置共同决定。

若要在 iPhone 14 上显示灵动岛，选择「设置 → 显示 → 灵动岛 → 始终显示」或「有实时活动时显示」，然后重启 iDroid。灵动岛由 iOS 绘制，开启后不会改变固件机型。

## 读取标签

1. 在安卓系统中打开 NFC，解锁手机，让 iDroid 在前台全屏运行。
2. 在 iDroid 的「设置 → 应用与文件 → iDroid 助手」中选择「安装」或「更新助手」。
3. 打开 iOS 桌面上的 iDroid 助手，点「扫描 NFC 标签」。核对安卓弹窗中的应用标识，点「仅允许本次」。
4. 将写有 NDEF 文本或网址的标签贴近手机 NFC 感应区。助手显示读到的内容，网址不会自动打开。要读下一张标签，请再发起一次扫描。

如果没有反应，先用安卓端确认标签中有 NDEF 消息，并检查系统是否允许 NFC 读卡。扫描最长持续 60 秒，点「停止」、锁屏或切出应用会结束扫描。扫描期间，安卓非接触式支付可能暂时不可用。

此功能通过安卓 NFC 硬件读取 NDEF。其他 iOS 应用须使用 `NFCNDEFReaderSession` 并保留必要的[应用权限](architecture.md#nfc-tag-reading)。不支持写卡、读取卡号、门禁卡模拟或 Apple Pay。
