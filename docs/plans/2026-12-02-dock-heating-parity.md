# 统一首页与萃取页 Dock 加热规则并移除萃取页快捷槽位按钮

- 需求与范围：
  1. 统一首页 Dock 与萃取页 Dock 的加热和启动逻辑：咖啡馆模式不看配方温度（开启一键萃取直接开萃、关闭只选不萃）；工作室模式看温度（无论一键萃取开或关，未达温直接走 `useCurveForPreheat` 自动调温，达温后不自动补发，需用户新点击；已达温待命时若一键萃取开启，点该槽位可直接开萃）。
  2. 移除萃取页右上角已被 Dock 替代的「快捷槽位」按钮及其弹窗入口（保留 1089 键本地化目录不破坏目录测试）。
  3. 调整萃取页 Dock 显示时机：只要不在萃取中（含预热下发、预热/降温中、达温尚未萃取），且非只读观察态、设置启用且窗口高度足够，均展示 Dock；萃取中、去皮开杯中与结果未知态隐藏。
- 来源分支/基线提交：`origin/develop` / `9789149f`（`dev-206`）。
- 工作分支：`fix/dock-heating-parity`。
- PR目标：`develop`。
- 改动文件与步骤：
  - `MainActivity.kt`：合并首页与萃取页 Dock 的 `launchShortcut` 加热与启动流程；移除 `fromDock` 独有的 `dockTemperatureReady` 拦截、`openLiveShortcut` 弹窗入口及 `confirmLiveShortcutPreheat` 分支；`liveShortcutBlock` 不再以 `brewPreparationState != IDLE` 或全局 `tareStartBlock(true)` 阻断 Dock 切换。
  - `LiveShortcutChoice.kt`、`ExtractionPageHost.kt`：精简 `operationBlock` 与宿主接口。
  - `ExtractionFragment.kt`：移除右上角 `liveShortcutsButton` 及弹窗代码；手动停止时同步撤销 `shortcutStart`；`dockAvailable` 改为 `visible && !active && !outcomeUnknown && owner?.scalePreflight != true`，使预热与达温未萃阶段均展示 Dock。
  - `custom_shortcuts.xml`、`settings_categories.xml`（中/英）：移除已废弃的 `shortcut_dock_temperature_outside_target`，更新 Dock 设置说明文案。
  - `LiveShortcutChoiceTest.kt`、`LiveShortcutWindowChecks.kt`、`ExtractionHistoryVisualMigrationChecks.kt`：更新单测与 Mock 窗口检查。
  - `AGENTS.md`（同步本机父目录 `/Users/boolean93/workspace/hoyi_app/AGENTS.md`）：移除 Astra 与 Sol 角色分工说明，保留通用体验优先与交付规范。
- 推送与合并：检查工作树 → 本地验证 → 推送工作分支并通过 `./scripts/create-pr` 创建 PR → 等待 `branch-policy` 与 `verify` 必需检查通过后合并。
- 验证证据：
  - `git diff --check`、`python3 scripts/git_policy.py branch`：通过（`GIT_POLICY_CHECKS_PASSED`）。
  - `python3 localization/android_resources.py --check`（1088 项、0 drift）与 `python3 localization/validate_catalog.py`（1089 键全部有效）：通过。
  - `./gradlew --no-daemon --console=plain --max-workers=2 -Dorg.gradle.jvmargs="-Xmx4g -XX:MaxMetaspaceSize=1g" :mobile:testMockUnitTest --tests '*LiveShortcutChoiceTest*' --tests '*ShortcutStart*' --tests '*HomeDirectPresetSlotsTest*' --tests '*SettingsCategoryTest*' --tests '*LanguageCatalogTest*' --tests '*AutoPreheatPresentationTest*' --tests '*StudioStartGate*' --tests '*DirectExtractionStart*' :mobile:assembleDebug :mobile:assembleMock :mobile:assembleMockAndroidTest :mobile:lintDebug`：通过（37/37 单测通过，Debug / Mock / MockAndroidTest 三包构建与 `lintDebug` 全部成功）。
- 协议与设备风险：不新增 BLE 协议报文、不改变自动预热取消/超时与未知记录门禁、不以 Mock 代替真实硬件验收。咖啡馆模式与既有首页快捷键和主开始按钮门禁一致；工作室模式继续由 `PreheatGate`/`MobileService.useCurveForPreheat` 与 `ShortcutStartPermit` 保护，达温不自动补发萃取。
- 发布：不发版、不修改默认版本号与正式签名。
- 回退：回退本分支 PR 即可恢复原行为；无历史数据迁移，不清除设备未知记录。
- 未完成与阻塞：真实设备硬件验收需在实机上验证；本次仅做本地 JVM 单测、静态检查与编译验证（未连接本地设备运行真机仪表测试）。

具体规则以 [Git工作流](../git-workflow.md) 为准。
