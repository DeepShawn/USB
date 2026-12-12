# USB

**Android USB 多文件系统扩展 · 原生存储管理工具与驱动库**

[![License: AGPL v3](https://img.shields.io/badge/License-AGPL--3.0-blue.svg)](LICENSE)
[![Status](https://img.shields.io/badge/status-planning-orange)](docs/plan/README.md)
[![Platform](https://img.shields.io/badge/platform-Android-green)](https://developer.android.com/)
[![UI](https://img.shields.io/badge/UI-LiquidUI%20%2B%20Material%203%20Expressive-purple)](docs/plan/v0.1.md)

USB 旨在通过 Android USB Host API 和用户空间文件系统驱动，扩展 Android 对 U 盘、移动硬盘、SSD 和读卡器的访问能力。在无需 Root 的常规使用场景中，提供统一的文件管理、磁盘管理及系统文件选择器接入。

> **开发状态：已立项，待实施。** 当前仓库仅包含计划及许可证，尚无可安装 APK、可运行驱动或经验证的文件系统支持。以下功能为目标，不代表现已实现。

## 功能目标

- USB OTG 设备枚举、授权、插拔检测、安全弹出和多设备管理。
- MBR、GPT 和无分区表磁盘识别；FAT12/16/32、exFAT、NTFS、Ext2/3/4 等文件系统分阶段支持。
- 文件浏览、复制、移动、删除、重命名、搜索、大文件流式传输和校验。
- SAF / DocumentsProvider 集成，让兼容应用访问 USB 文件。
- 磁盘诊断、镜像备份、格式化、完整性检查及可选的高级加密卷支持。
- 完全离线、免 Root 优先；Root 增强功能与普通模式严格隔离。

## 技术路线

原生 Kotlin / Android NDK / CMake / JNI；Jetpack Compose 与原生 Android View；USB Host、SCSI、BOT、统一块设备与 VFS 抽象。最低 Android 版本暂定 8.0（API 26），以实际依赖验证为准。

UI **直接引用 [DeepShawn/LiquidUI](https://github.com/DeepShawn/LiquidUI) 原生实现与 Google 官方 [Material 3 Expressive](https://developer.android.com/develop/ui/compose/designsystems/material3)（MT3E）组件**。官方 Material 组件经 Google Maven 引入，LiquidUI 经上游原生源码或正式发布的原生库接入；禁止 WebView 套壳、复制或自行仿制上游已有组件。统一主题、无障碍和降级策略，详见开发计划。

## 开发路线

| 版本 | 目标 | 状态 |
| --- | --- | --- |
| v0.1 | 工程初始化、USB 通信、块设备与分区验证 | 待实施 |
| v0.2 | FAT32 / exFAT 安全读写和基础文件管理 | 待实施 |
| v0.3 | NTFS / Ext 系列只读、多分区、大文件 | 待实施 |
| v0.4 | SAF 系统集成及后台传输 | 待实施 |
| v0.5 | 磁盘工具及诊断 | 待实施 |
| v0.6 | 高级文件系统及受控写入 | 待实施 |
| v0.7 | 加密卷、UAS、Root 增强研究 | 待实施 |
| v1.0 | 完整测试、安全审计、正式发布及 SDK | 待实施 |

## 文档

- [开发计划索引](docs/plan/README.md)
- [v0.1 总体开发计划](docs/plan/v0.1.md)
- [开源许可证](LICENSE)

## 构建与贡献

Android 工程尚未初始化，因此暂不提供构建命令或下载入口。实现阶段将提供可复现的 Gradle/NDK 构建、依赖锁定、测试报告和兼容性清单。欢迎通过 Issues 提交建议；涉及磁盘写入的变更必须附完整性验证证据，未经验证的驱动默认只读。

## 安全说明

普通 Android 应用不能保证将自定义文件系统全局挂载到 /storage；SAF 集成并不等同于内核挂载。未经协调禁止系统驱动和应用驱动同时写入同一磁盘。实验性功能可能存在数据风险，请使用备份或专用测试设备。

## License

GNU Affero General Public License v3.0 only（SPDX: AGPL-3.0-only）。见 [LICENSE](LICENSE)。第三方依赖遵循其各自许可，分发时保留相应版权、许可证及源码提供义务。
