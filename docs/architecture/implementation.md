# 实现与构建

## 模块与生命周期

- `:core` 是无 Android 依赖的 Kotlin/JVM 库。`BlockDevice.read` 每次最多 1 MiB，必须完整返回。扇区大小为 512 至 4096 的 2 次幂，总字节数受有符号 Long 限制。`slice` 先检查剩余容量，防止整数回绕和跨分区读取。只读路径没有写缓存。
- `BulkPipe` 封装一个 USB 接口。`Bot` 串行化同一接口上所有 LUN 的命令和状态传输。每次批量读取最多 16 KiB。超时、短包、标签或剩余长度不匹配均拒绝返回数据。传输错误会尝试 Bulk-Only Reset 和清除两端点 HALT，失败后废弃会话。设备命令失败时读取 sense。只在首次 TEST UNIT READY 报 UNIT ATTENTION 时重试一次。
- `ScsiDisk` 使用 READ CAPACITY(10)，必要时使用 (16)。只有后者返回的扇区指数可用于展示物理扇区大小。READ(10) 跨 32 位 LBA 时使用 READ(16)。Android 无法区分 GET_MAX_LUN 请求的 STALL 和其他负返回，此时只探测 LUN 0，仍需完成后续读命令。
- `inspect` 处理无分区表卷、主分区、扩展分区链以及含保护 MBR 的 GPT。拒绝混合 MBR、重叠分区、主备 GPT 不一致和异常 CRC。不自动修复。EBR 最多 128 项，GPT 最多 4096 项且条目区不超过 1 MiB。
- `ReadVolume` 提供目录与按偏移读取。`VolumePath` 限制路径分量、层级和控制字符。每个目录最多 8192 项。对不支持的布局或无法区分的记录，可能拒绝整个目录。签名匹配不能证明文件系统可用。
- `:app` 通过不可变的一次性授权回调和 UsbManager 再核验权限，使用 `claimInterface(..., false)`，不会强行分离系统驱动。每次设备会话持有独立句柄，断开后撤销共享、取消任务、等待正在执行的操作退出并释放句柄。设备身份和 URI 只在当前会话内有效。
- `UsbDocumentsProvider` 需要系统 MANAGE_DOCUMENTS 权限或 Android 颁发的 URI 授权。卷默认不公开。开启时创建随机根 ID，只提供目录和只读代理文件描述符。每次代理读取前后检查会话，禁止原始块设备作为文档发布。
- `TransferService` 仅由用户操作启动，为单任务 dataSync 前台服务。通知不含文件名。用户取消、系统超时、卷断开或校验错误均不得报告成功。不持久化任务，进程结束后不续传。整盘备份按块顺序读取，无法保证源盘被其他程序修改时的一致性。

## 组件与许可

| 组件 | 来源与边界 |
| --- | --- |
| LiquidUI | [固定提交](https://github.com/DeepShawn/LiquidUI/tree/0ae920091b3b2b18620213ab22f17acbf11f750b/native)，MIT。上游 Android Activity 是展示程序。直接编译其 `core/paint.cpp`，经 JNI 调用 `Paint::gradient` 和 `Paint::glass`，用 AndroidView 承载静态背景。未引入网页、示例界面、壁纸或字体。该 C++ 接口不是稳定 SDK。 |
| Compose | Google Maven，BOM 2025.12.01，固定 Material 3 1.5.0-alpha13。BOM 默认的 1.4.0 将 Expressive 主题设为内部可见。仅在主题和加载指示器使用官方实验性 opt-in。升级时复查 API 与最低构建要求。 |
| 无障碍 | 操作、内容和进度均由 Compose 提供。玻璃背景不获取焦点。低内存设备、系统关闭动效、用户关闭玻璃或 JNI 加载失败时使用不透明表面。系统深浅色，API 31 起使用动态色。 |
| FatFs | [R0.16 patch 1](https://github.com/abbrev/fatfs/tree/30ca13c62615df0d2e9104ab41256985b96590c1)，ChaN 宽松许可。通过自定义只读块回调和 UTF-16 长文件名接入，编译时禁用写入。CMake 在生成的编译单元内检查 exFAT 有效数据长度，并在打开文件时将它传给当前请求。JNI 只请求有效区间内的文件数据，其余部分按逻辑长度补零。未修改子模块。C++ 只在当前调用持有 JNI 引用，结束后卸载。 |
| NTFS 与 Ext | 在 Kotlin 块设备层实现有限的只读解析。未直接链接 NTFS-3G 或 lwext4，避免在尚未验证移植和许可证前引入完整读写驱动。ntfs-3g、e2fsprogs 只用来制作和交叉检查测试镜像。 |

工具链为 JDK 21、JVM 字节码目标 17（核心及应用）、Gradle 8.13、AGP 8.13.2、Kotlin 2.2.21、compile/target 36、min 26、NDK 29.0.14206865、CMake 3.22.1。版本目录、Gradle 锁和 Git 子模块共同记录依赖。APK assets 含项目和第三方许可。

## 宿主机工具

Linux 下设置 JAVA_HOME 指向完整 JDK，准备 C/C++ 编译器、CMake 3.22+ 和 Ninja。核心 JAR 可独立执行分区、NTFS 和 Ext 解析。FAT32/exFAT 需要匹配宿主架构的 JNI 库。

```sh
./gradlew :core:assemble :tools:disk-image:installDist
cmake -S drivers/fat -B drivers/fat/build -G Ninja
cmake --build drivers/fat/build
export JAVA_OPTS="-Djava.library.path=$PWD/drivers/fat/build"
tools/disk-image/build/install/disk-image/bin/disk-image disk.img 512
tools/disk-image/build/install/disk-image/bin/disk-image disk.img 512 /
tools/disk-image/build/install/disk-image/bin/disk-image disk.img 512 /file.txt
```

只接受普通文件。以上命令分别显示布局、列出可识别卷根目录、计算卷内文件的 SHA-256。省略扇区参数时使用 512 字节。应用与宿主机均不写入来源镜像。

## 系统挂载卷的写入

Android 0.1.1-dev 的「选择写入文件夹」使用系统 SAF 客户端接口。应用请求本地目录树，不持久化授权。目标限定为系统标准外部存储提供器 `com.android.externalstorage.documents`，操作前检查树范围、读写授权、目录内容和项目能力。导航只使用系统返回的文档 ID。用户空间磁盘驱动、只读代理和来源镜像的打开方式不变。

- 复制只创建新文件。确认前显示目标存储、目录和名称，写入前和提交前重新检查冲突。临时文件使用随机名，输出描述符通过 `fstatvfs` 预检可用空间。用 256 KiB 缓冲区流式写入并计算 SHA-256，刷新并同步文件描述符，关闭后重新打开核对字节数与摘要。写入或校验未完成时不提交最终名称，尽量清理本次临时文件。
- 重命名不重试。Android 9 在成功重命名后可能查找旧路径并返回文件不存在。遇到这种情况重新列目录检查旧名消失、新名称和元数据匹配，复制任务再读取最终文件验证摘要。删除只接受用户确认的单个文件，重新核对列表中的原条目，操作后检查目录。
- 系统管理挂载、缓存和并发访问。SAF 无法保证跨应用互斥、条件式重命名或断电原子性。其他应用同时修改目录、进程被杀或设备断开时，请重新核对实际文件及临时文件。同步与回读不替代安全弹出。仅支持系统允许创建、写入、改名和删除临时文件的目录，单个目录最多列出 8192 项。

## 0.1.3-dev 文件夹传输

手机源限定为系统外部存储提供器授权的内部存储普通子目录，不接受根目录和 Android 子树。传输前枚举目录并验证 ID、父子关系、可移植名称、大小、权限及时间。一次最多 8192 项、64 层。复制为默认行为，移动需用户明确选择。两种目标复用 `transferTree`，完成最终路径的结构、长度和逐文件 SHA-256 回读后，移动还需复查整个源清单和所有源文件的内容。清理逐项检查连接和身份，从子项到父目录处理。系统提供器缺少跨卷事务和“仅为空时删除”的原子接口，不能保证并发修改安全。

- 系统目标使用其他存储卷的目录授权。在同一父目录新建随机 `usb-*.part` 目录，保留相对路径，逐文件同步后改为最终名。失败时不递归清理未知内容。可检查残留临时目录。
- 直连仅对已通过检查的 USB BOT exFAT 分区提供一次性显式写入。普通浏览、磁盘镜像、共享提供器与 FatFs 本身均保持只读。沿用不强占接口的 USB 会话，并在独占期间拒绝其他线程访问同一 BOT。写入前复查分区和卷身份，用 MODE SENSE 检查写保护，预检 SYNCHRONIZE CACHE。WRITE(10/16) 按逻辑扇区和卷边界限制，每段最多 16 KiB，错误不重放。
- `ExFatLayout` 检查主备引导、FAT、目录校验、分配位图与大写表，遍历现有分配并比对占用。仅支持单 FAT，最多 33554432 簇、每目录最多 8 MiB、累计目录检查最多 256 MiB。拒绝不支持的特殊记录。新数据流各需连续空间，使用 NoFatChain。根目录末尾必须有足够空项，不重用已删除记录，不改 FAT，不覆盖已有文件。
- `ExFatCreate` 先在空闲区域写数据和新目录，刷新后设置主引导的 VolumeDirty，写入新增位图位和根目录末尾，以刷新和扇区回读分隔各步骤。成功时清除标志并将 PercentInUse 置为未知，重新用只读 FatFs 逐文件校验。元数据提交期间延后响应普通取消。断电可能损坏卷，失败无法保证回滚，清理中断可能仅移除部分源项目。未获真机验证。
