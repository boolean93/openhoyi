# 萃取进行中锁定在实时曲线页

- 需求与范围：用户确认在萃取进行中不允许离开实时曲线页切到首页、曲线、历史、豆子、电子秤或设置等其他页面，避免误触切走导致红色「立即停止萃取」按钮离开视野；一旦萃取结束（`ENDED_OBSERVED`）或断连进入结果未知（`OUTCOME_UNKNOWN`），必须立即解锁全部导航以便排查设置与日志。
- 来源分支/基线提交：`develop`（`da84f295`）
- 工作分支：`feature/lock-nav-during-extraction`
- PR目标：`develop`
- 改动文件与步骤：
  - `mobile/src/main/kotlin/io/openhoyi/mobile/ExtractionNavigationLock.kt` & `ExtractionNavigationLockTest.kt`：新增纯策略 `ExtractionNavigationLock.isLocked(shotState, manualShotActive, scalePreflight)`，仅在 `STARTING` / `RUNNING` / `STOP_REQUESTED`、被动拨杆运行中或起萃前电子秤准备中返回 `true`，结束与 `OUTCOME_UNKNOWN` 立即返回 `false`。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/TaskNavigationView.kt` & `values*/extraction_navigation_lock.xml`：增加 `setNavigationLocked(locked)`，锁定期间侧边栏/底栏导航项视觉置灰（`alpha = 0.38f`）且禁点，并在无障碍描述中注明「萃取中不可切换」。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/MainActivity.kt`：在 `shellRefresh`、`publishService`、`showCurrent` 同步锁定态；锁定且位于萃取页时拦截 `select`、`navigateBack`、`openSettingsSection`、`openScale`、`openScaleFromSettings`、`openCoffeeConnectionWizard` 与外部导航 Intent；若 App 萃取活跃但尚未在萃取页则自动保持在实时曲线页。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/PassiveExtractionHostActivity.kt` & `ExtractionFragment.kt`：独立被动萃取浮层在运行期间禁用返回与取消按钮，结束或断连立即解锁；萃取页「选豆与投粉确认」入口在运行中禁止拉起子页面。
  - `mobile/src/androidTest/kotlin/io/openhoyi/mobile/ManualLiveNavigationChecks.kt` & `RightLeverAutoVisualChecks.kt`：更新导航验收断言，覆盖萃取中拦切页/拦返回、结束后立即解锁。
- 推送与合并：本地运行 `./scripts/create-pr`（含全量 verify）→ 创建 PR → 等待 `branch-policy` 与 `verify` 通过后合并 `develop`。
- 协议与设备风险：纯 UI 导航锁定，不改变任何 BLE 协议、停机指令、状态机或持久化恢复记录；`OUTCOME_UNKNOWN` 明确不锁导航，保障异常排障可达。
- 发布：不直接发正式版；合入 `develop` 后跟踪 Develop 自动测试版 APK 发布。
- 回退：直接 revert 本 PR 提交即可，无数据格式变更。

具体规则以 [Git工作流](../git-workflow.md) 为准。
