# 只读开发快照验证记录

2026-12-12，Android 0.1.0-dev。以下是 Linux x86_64 宿主机与 Android 9（API 28，x86_64）软件模拟器的实测范围。**没有实体手机连接 USB 存储的结果，v0.1 仍未通过发布门槛。**

## 验证结果

| 检查 | 观察结果 |
| --- | --- |
| 构建 | JDK 21，Gradle 8.13，SDK 36，NDK 29.0.14206865。依赖已缓存后，clean 后离线构建、核心测试及 Lint 通过。联网 Lint 为 0 错误、12 条版本升级提示。 |
| APK | 调试签名通过 apksigner 验证，zipalign 16 KiB 检查通过。含 arm64-v8a 与 x86_64 的 usb_glass 和 usb_fat。清单无 INTERNET、全盘文件访问或 Root 权限。 |
| 核心单测 | 22 项通过。7 项 BOT、9 项分区与块设备、3 项卷与路径、3 项整盘导出。含 600 个固定种子元数据扰动样本，不能替代持续模糊测试。 |
| USB 协议 | 使用模拟 BulkPipe 验证探测至 MBR 读取、双 LUN 并发、512e 信息、超过 32 位 LBA、短包、CSW 错误、sense、超时、复位失败和拔出取消。未验证真实 USB 控制器行为。 |
| 分区 | 512 B、4Kn、超过 2 TiB 寻址、MBR 与链式 EBR、GPT 主备 CRC、混合表拒绝、截断、重叠与越界。另用 sfdisk 构造 GPT 并读出其中的 FAT32。 |
| 文件读取 | 六种格式的独立镜像均能读出测试文件。交叉比对测试内容 SHA-256，检查完整镜像前后哈希相同。破坏 exFAT 引导校验、构造有效长度异常的文件或设置 Ext 恢复位时读取失败。 |
| 大文件 | exFAT 中的 4,294,967,302 字节文件，以 128 MiB JVM 堆完整读取，SHA-256 为 `eb3cacf558f165d2bd8b262299f7e6a1008cbd9c4e01b93e45cdc15daab9fb49`，与宿主机生成的独立原件一致。 |
| JNI | Linux GCC 14 的 ASan、UBSan 和 JVM -Xcheck:jni 下抽查 FAT32 和 exFAT 各一份，未见异常。未对所有镜像或 Android 原生代码完成全面安全审计。 |
| 应用 | 软件模拟器正常安装、启动，通过系统文件选择器打开 96 MiB FAT32 镜像，列出中文文件、计算哈希并导出到下载目录。回读及 ADB 取回复核均为 `1a3672c82c36f7f0994a816fbc678ab39521aa4301eb98be7aef6441d9809f10`。 |
| SAF | Android 仪器测试使用模拟卷，验证列目录、4 GiB 以上偏移读取、拒绝写入与路径穿越、撤销后拒绝新旧句柄。首次安装后立即测试出现模拟器内容提供器启动超时，单独重跑通过。未实测两类外部客户端和真实热拔。 |

## 已知边界

| 格式 | 只读路径 | 限制 |
| --- | --- | --- |
| FAT32 | FatFs R0.16，长文件名和目录 | 需要可识别的引导字段和正常卸载状态。仅用 CP437 解码旧式短文件名。 |
| exFAT | FatFs，UTF-16，64 位文件大小 | 1.0，单 FAT，校验主引导区，拒绝脏卷及有效数据长度与文件长度不相等的条目。 |
| NTFS | 3.1，MFT 记录修复序列检查、目录索引、驻留或普通非驻留数据 | 不跟随重解析点，不开放压缩、稀疏、加密、属性列表、备用流或日志恢复。部分条目会隐藏或在打开时被拒绝。 |
| Ext2/3 | 干净卷、普通文件和目录、直接和间接块 | 不跟随符号链接，不读取特殊文件，不做日志回放。 |
| Ext4 | 1 至 4 KiB 块、普通 extent、有限的 metadata_csum 检查 | 不支持加密、内联数据、哈希索引目录、空洞和未初始化 extent，遇到不支持的标志可能拒绝整个目录。 |
| 其他 | 部分引导签名提示 | FAT12/16、BitLocker 等尚无文件读取保证。UAS、加密卷、APFS、HFS+、Root 和写入均未开放。 |

驱动没有实现挂载系统的完整权限语义。只在信任的介质上显式共享需要的卷。损坏介质仍可能导致错误、耗时或看到不一致的元数据。只读不会阻止其他应用或系统在同一时间修改源文件。对未能完成回读验证的副本，请不要据此删除原件。

## 复现

按[工程说明](../architecture/implementation.md)准备工具链。在 Ubuntu 上安装 `dosfstools exfatprogs ntfs-3g mtools e2fsprogs fdisk ninja-build`，确保 CMake、JAVA_HOME、Android SDK 及 UTF-8 locale 可用。

```sh
python3 -m venv /tmp/usb-fixtures
. /tmp/usb-fixtures/bin/activate
python3 -m pip install -r tests/integration/requirements.txt
./gradlew :core:test :app:assembleDebug :app:lintDebug
tests/integration/images.sh
```

集成脚本仅操作 mktemp 创建的临时普通文件。最后几项故意构造损坏镜像，检查预期拒绝原因。使用模拟器运行 `./gradlew :app:connectedDebugAndroidTest` 可验证 SAF。实体 USB 按[真机验收步骤](../../tests/hardware/README.md)单独记录。
