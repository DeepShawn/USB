# USB

**Android USB 存储管理工具与只读驱动库 · 0.1.2-dev**

[![License: AGPL v3](https://img.shields.io/badge/License-AGPL--3.0-blue.svg)](LICENSE)
[![Android](https://img.shields.io/badge/Android-8.0%2B-green)](https://developer.android.com/)
[![Status](https://img.shields.io/badge/status-hardware%20verification%20pending-orange)](docs/compatibility/validation.md)

USB 是一个原生 Android 应用，使用 USB Host、SCSI/BOT 和用户空间驱动，无需 Root 或网络。对系统已经挂载的 U 盘，可在用户授权的目录中复制文件、新建文件夹、重命名和删除文件。还可以从原始磁盘镜像浏览文件、计算 SHA-256、导出副本，也能通过系统文件选择器向兼容应用临时提供只读访问。

**当前是开发快照。** 已通过宿主机镜像和部分 Android 模拟器测试。尚无实体 USB 设备的成功记录，v0.1 真机验收仍开放。裸盘和镜像仅支持只读访问，不提供格式化、修复及日志重放。请先使用有备份的测试介质。

## 写入 U 盘

1. 连接 U 盘，等待 Android 挂载。在首页点「选择写入文件夹」，从系统选择器的侧栏切换到 U 盘，选中目标文件夹并允许访问。如果根目录不可选，请进入或新建子目录。确认顶部显示的是目标盘和路径。
2. 点「从手机复制」，选择一个本地文件，核对目标位置和名称，点「开始复制」。应用保留原件，遇到同名文件需要先换名。请等到回读校验完成。可在传输中取消。
3. 可点「新建文件夹」，或点项目旁的菜单重命名文件和文件夹。删除仅限单个文件，确认后直接删除，无法撤销。
4. 写入期间请勿拔出设备或让其他应用同时改动目录。失败或断开后检查目标文件和残留的 `usb-*.part` 临时文件。完成后使用 Android 的安全弹出功能。

该入口使用系统文件选择器的临时目录授权，支持 Android 标准外部存储提供器。可写格式取决于手机系统。若 U 盘未挂载、系统只读或 ROM 未提供兼容目录，应用无法直接写入。无需开启 OEM 解锁。

## 只读浏览与导出

1. 在应用中打开本地未压缩的原始镜像，按镜像选择 512 B 或 4096 B 逻辑扇区。也可连接 OTG 设备，刷新列表并选择「授权并只读识别」。如果 Android 已挂载该卷，请使用上面的文件夹入口或系统文件管理器。
2. 查看设备、LUN、容量和分区范围。仅识别出签名的卷没有文件浏览入口。对于已支持的卷，可浏览目录、搜索当前目录并按名称或大小排序。
3. 点选文件计算 SHA-256，或通过系统选择器把副本保存到另一台存储设备。导出后会回读校验。目标空间不足、取消或中断可能留下不完整的文件。整盘备份还可能包含已删除的数据。
4. 如需让其他应用读取，开启对应卷的「在系统文件选择器中共享此卷」。在其他应用中使用系统打开文件功能，选择对应的 USB 来源。关闭开关、关闭会话、拔出或进程退出后旧 URI 失效。已复制到其他应用的数据无法撤回。
5. 关闭会话以释放本应用占用的接口。若系统仍挂载该卷，请另外使用系统的安全弹出功能。

### exFAT 能识别却打不开

如果没有「浏览文件」，请查看分区下方的提示。若提示未正常卸载、介质故障或引导区校验失败，请先在能读取该盘的电脑上备份数据，不要格式化。若点进「浏览文件」后失败，请记录目录页的错误提示，无需分享文件名。0.1.2-dev 修正了含有预分配文件的部分目录打不开的问题。直连时仍只能从 U 盘读取，无法将手机文件移入未挂载的 U 盘。

## 构建

需要 JDK 21、Android SDK、CMake 和仓库指定的 NDK。源码包如已含两个上游源码目录，可跳过 Git 子模块命令。

```sh
git submodule update --init --recursive
sdkmanager "platforms;android-36" "build-tools;35.0.0" "ndk;29.0.14206865" "cmake;3.22.1"
./gradlew :app:assembleDebug :core:test :app:lintDebug
```

APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。支持 arm64-v8a 和 x86_64。应用首次构建需下载固定的构建依赖，运行时无需网络。调试签名只供开发测试。

## 能力与路线

| 范围 | 当前实现 | 仍需验证或开发 |
| --- | --- | --- |
| v0.1 | Kotlin、NDK、LiquidUI 原生渲染、Material 3 Expressive、USB 授权与插拔、BOT、64 位块设备、MBR/EBR/GPT | 实体 Android 主机直接读取 BOT 设备、ROM 和供电兼容性 |
| v0.2 | 系统挂载卷的目录授权与文件写入、FAT32 和 exFAT 只读驱动、搜索和导出校验 | 独占直连写入、跨卷移动及异常拔出完整性 |
| v0.3 | NTFS 3.1、Ext2/3/4 的只读子集、多分区、超过 4 GiB 的 exFAT 文件测试 | 更广特性与硬件覆盖 |
| v0.4 | 按卷授权的只读 DocumentsProvider、随机读取、前台传输和取消 | 两类外部客户端、后台限制及真机热拔验收 |
| v0.5 | 只读顺序测速、镜像备份、导出回读校验 | 格式化、完整性诊断及更多磁盘工具 |
| v0.6–v1.0 | 暂未发布 | 受控写入、高级格式、UAS、加密卷、可选 Root、完整审计与正式签名 |

## 开发与验证

- [开发计划索引](docs/plan/README.md) 和 [总体路线](docs/plan/v0.1.md)
- [核心接口、构建与上游依赖](docs/architecture/implementation.md)
- [能力边界与测试报告](docs/compatibility/validation.md)
- [真机验收步骤](tests/hardware/README.md) 和 [待验证项](review/readonly.md)
- [第三方许可](THIRD_PARTY_NOTICES) 和 [项目许可证](LICENSE)

项目使用 GNU Affero General Public License v3.0 only（SPDX: AGPL-3.0-only）。分发修改版时请同时履行对应源码和第三方许可义务。
