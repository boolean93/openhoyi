# 曲线已删除撤销提示自动消失与背景适配

- 需求与范围：修复删除自定义曲线或自动手冲编排后，曲线列表顶部「曲线已删除 / 撤销」提示一直不消失的问题；补充 6 秒单调时钟自动消失、手动关闭按钮（×）、Tab 隐藏/恢复生命周期同步，以及照片背景下的圆角描边卡片样式与底部间距，避免直角实黑条压住搜索框。
- 来源分支/基线提交：`develop`（`034716936c3d76b24a2727376b75ce4e0bb0acf9`）。
- 工作分支：`fix/curve-delete-undo-dismiss`（工作树 `openhoyi-curve-delete-undo`）。
- PR目标：`develop`。
- 改动文件与步骤：
  - `mobile/src/main/kotlin/io/openhoyi/mobile/CurveDeletionUi.kt`：引入 `PendingCurveDeletionState` 管理 6 秒单调时钟有效期，调度自动消失并在脱离窗口/暂停时清理回调；增加满足 48dp 触控与统一字号的关闭按钮；改为 `style.surface` 圆角描边卡片并调用 `keepOwnBackdropTreatment()` 与底部 8dp 间距。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/MobileApplication.kt`：使用 `PendingCurveDeletionState` 托管待撤销状态并提供剩余时间与清理入口。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/CurveFragment.kt`：在 `onHiddenChanged` 和 `onDestroyView` 同步调用 `deletionUi.pause()` / `deletionUi.refresh()`。
  - `mobile/src/test/kotlin/io/openhoyi/mobile/CurveDeletionTest.kt`：新增 `pendingDeletionExpiresOnTimeoutAndClearsOnDismissOrReplacement` 单测。
- 推送与合并：检查工作树 → 本地验证 → 普通推送工作分支 → 通过 `./scripts/create-pr` 跑全量 `verify-pr-checks full` 并创建 PR → 等待 `branch-policy` 与 `verify` 两项必需 CI 通过后合并。
- 验证证据：本地运行 `CurveDeletionTest`、`:mobile:assembleMock`、`:mobile:lintDebug`，随后由 `./scripts/create-pr` 执行完整 `scripts/verify-pr-checks full`；真机/平板 UI 实拍未执行，需如实记录。
- 协议与设备风险：无协议、蓝牙命令、存储格式或设备写入改动；仅调整应用内存中的撤销提示展示窗口、关闭动作与卡片样式，不影响曲线归档存储、快捷槽投影、历史记录或活动曲线保护。
- 发布：不发版，仅合入 `develop`。
- 回退：直接 revert 本 PR 提交即可恢复原状，不影响已归档曲线存储（v1/v2）、历史记录或任何设备操作记录。
- 未完成与阻塞：未进行真机/平板安装与照片/纯色背景实拍，GitHub 必需 CI 待 PR 创建后运行。

具体规则以 [Git工作流](../git-workflow.md) 为准。
