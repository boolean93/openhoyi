# 设置页更新下载进度改为 MB 并展示速度与预计剩余时间

- 需求与范围：将更新下载进度展示由字节（`已下载 X / Y 字节`）改为 MB 范围（一位小数），并实时估算下载速度（`KB/s` / `MB/s`）与预计剩余时间（秒 / 分 / 小时），同时覆盖设置页内联更新卡片与其他页面的悬浮下载提示。
- 来源分支/基线提交：develop / ee49445f。
- 工作分支：fix/update-download-progress；PR 目标：develop。
- 改动文件与步骤：
  - 新增 `ReleaseDownloadProgress.kt`：4 秒滑动窗口速率与 ETA 估算器（带 0.5 秒预热保护与重试/切源自动重置）、MB/速率/ETA 格式化与统一文案拼装。
  - 更新 `ReleaseDownloadController.kt`：在下载状态中维护 `bytesPerSecond` 与 `remainingSeconds`，并在重试、校验、完成、取消、失败及清理时重置。
  - 更新 `ReleaseUpdateCard.kt` 与 `ReleaseDownloadProgressPrompt.kt`：复用统一进度文案格式化，进度条值加边界钳位。
  - 更新中英文字符串资源与本地化目录（`values/strings.xml`、`localization/catalog/source.json`、`localization/catalog/en.json`、`values-en/strings.xml`）。
  - 新增 `ReleaseDownloadProgressTest.kt` 单元测试覆盖单位换算、ETA 分类、滑动窗口速率、重试重置及控制器状态流转。
- 推送与合并：普通推送，通过 `./scripts/create-pr` 本地完整检查，等待精确 head 的 `branch-policy` 与 `verify` 通过后合入 `develop`。
- 验证证据：本地化目录与生成资源检查、`mobile` 单元测试、完整 `./scripts/create-pr --check-only` 检查（构建、单测、Android Lint、本地化与发布签名保护）。未修改硬件/蓝牙/安装校验逻辑。
- 协议与设备风险：不改动下载传输、源切换、SHA-256/签名校验、持久化日志、安装租约、蓝牙或咖啡机协议；仅改进下载进度展示与估算逻辑。
- 发布与回退：不单独发版或安装；沿用既有 `develop` 发布通道。回退本 PR 即可恢复原进度文案，不涉及用户数据迁移。
