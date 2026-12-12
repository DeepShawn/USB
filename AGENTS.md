# USB 开发约定

开发范围、发布门槛和安全约束见 [总体计划](docs/plan/v0.1.md)。现状记录在[验证报告](docs/compatibility/validation.md)。

- 使用 `git submodule update --init --recursive` 获取固定的 LiquidUI 和 FatFs。不要复制或仿制上游已有 UI 控件。依赖变化同步更新锁、来源与许可证。
- 用户空间块设备和驱动默认只读。不要强制抢占系统驱动。CI 只操作临时普通镜像，不接触用户磁盘。
- 编译与检查使用 `./gradlew :app:assembleDebug :core:test :app:lintDebug`。文件系统代码还需运行 `tests/integration/images.sh`。文档相对链接使用 `python3 tools/check_docs.py`。
- 如实区分模拟器、模拟传输、独立镜像和真机证据。新增评审问题记入 review/。
