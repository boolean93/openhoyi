# OpenHOYI × Studio（xBloom 风格）双界面一键切换

- 需求与范围：在完整保留现有经典（Classic）界面与全部功能、协议、测试契约的前提下，新增「界面风格：经典 / Studio」全局一键切换。Studio 风格融合 xBloom/Braun 硬件美学：深色 OLED 纯黑与浅色暖瓷白卡片双主题、5×7 无框高对比 LED 点阵数字、多段 7 行点阵柱状图实时萃取进度（支持 1–20 段）、Apple 同心胶囊几何与精致线条动作图标、莫兰迪配方/豆仓色卡、可折叠曲线详情「萃取方案」、曲线与编排编辑器适配、设置页控件分组与间距优化、暗色 AI 聊天对比度修复，以及 360×780dp 手机竖屏全页面适配。
- 来源分支/基线提交：`origin/develop` @ `f3245b2e`（合入前已同步 `origin/develop`）
- 工作分支：`feature/studio-interface-style`
- PR目标：`develop`
- 改动文件与步骤：
  1. 偏好与本地化：`AppAppearancePreference.kt`、`SharedAppearanceStorage.kt`、`AppThemePalette.kt`、`AppThemePreferencesCard.kt`、`localization/`、`values*/strings.xml`、`values*/advanced_navigation.xml`、`AppAppearancePreferenceTest.kt`、`LanguageCatalogTest.kt`、`LanguageDraftTest.kt`、`ResourceMessageTest.kt`。
  2. 原生 Studio 核心视觉组件：`StudioVisualComponents.kt`（`StudioCapsuleGeometry`、`StudioActionIcons`、`StudioNavIconView`、`StudioDotMatrixView`、`StudioStageStepperView`（1–20 段 7 行垂直点阵柱状图）、`StudioLiveTelemetryPanel`（平板单行 / 手机双行自适应）、`StudioMorandiPalette`、`MorandiCoverBadgeView`、`MorandiRecipeHeroView`、`StudioSpecStripView`、`StudioStageBarGraphView`、`StudioBoilerPanel`、`mirrorText`）。
  3. 全局样式、导航与设置：`TaskProductVisualStyle.kt`、`TaskShellVisualStyle.kt`、`TaskNavigationView.kt`、`TaskPageFrame.kt`、`SettingsGroupMaterial.kt`、`SettingsBinaryChoice.kt`、`MachineSettingsControls.kt`、`SettingsDeviceControls.kt`、`HoyiSwitch.kt`、`AppDialog.kt`、`TaskProductFormStyle.kt`。
  4. 主屏与二级页 Studio 适配：`HomeFragment.kt`、`MachineHomeView.kt`、`HomePresetGrid.kt`、`MachineModeControls.kt`、`CurveFragment.kt`、`CurveRecipePlanView.kt`（默认折叠「萃取方案」与诚实柱高）、`CurveEditorActivity.kt` / `TaskCurveEditorForm.kt` / `CurveEditorSegments.kt` / `CurveStageCountTabs.kt`、`CurveSequenceEditorActivity.kt`、`ExtractionFragment.kt`、`ExtractionActivity.kt`、`TaskExtractionWorkspace.kt`、`ChartSeriesSelector.kt`、`ExtractionHistoryVisualStyle.kt`、`HistoryBrowser.kt`、`HistoryDetailContent.kt`、`BeanInventoryFragment.kt`、`ScaleVisualStyle.kt`、`ScaleFragment.kt`、`ScaleActivity.kt`、`ScaleTrendView.kt`、`AiChatPresentation.kt`。
  5. 手机竖屏（`360×780dp`）专项适配与实测：修复 `StudioBoilerPanel.readoutRow` 在竖屏精确测量下的 `LinearLayout.layoutHorizontal` NPE，竖屏锅炉单列堆叠、底部导航悬浮胶囊、2 行点阵实时遥测条（兼容 10 段点阵柱）、曲线详情横向滚动柱图与编排单列步进器。
- 推送与合并：检查工作树 → `./scripts/create-pr --check-only` 本地全量检查 → 普通推送工作分支 → `./scripts/create-pr` 创建 PR → 等待 `branch-policy` + `verify` 通过后合并 → 跟进 `develop` 推送 CI（`verify`、`lifecycle`、`upgrade`）与 `develop-apk.yml` 自动测试版出包。
- 验证证据：
  - 平板实机（Xiaomi Pad 5 Pro `M2105K81AC`, `192.168.31.201:5555`）标准 Mock 包（`io.openhoyi.mobile.mock`, `versionCode=170`）逐页验收：
    - Studio 浅色 / 深色 OLED / Classic 零回归对比验证（首页、曲线库与默认折叠详情、实时萃取 2/3/10 段点阵柱生长动画与三处细节修复、历史、豆仓、电子秤、设置页间距修复、曲线/编排编辑器、AI 聊天暗色气泡与发送按钮）。
    - 360×780dp 手机竖屏全 6 个 Tab（首页、曲线列表与 10 段详情、10 段萃取、历史、豆仓、电子秤、设置）实机验证通过。
  - PR 创建前将通过 `./scripts/create-pr` 执行与 CI 一致的完整本地 verify 检查（单测、Debug/Mock 构建、Lint、本地化校验等）。
- 协议与设备风险：无 BLE 协议、写入门禁、状态机或存储兼容破坏；默认 `AppInterfaceStyle.CLASSIC`，所有 Studio 视觉改动严格隔离在 Studio 分支，旧版降级忽略未知偏好键。
- 发布：合并 `develop` 后由已授权的 `develop-apk.yml` 自动测试预发布通道构建并发布 `dev-<versionCode>` 测试版（不触碰 `main` 或正式版）。
- 回退：通过 PR revert 或在设置中切回「经典」即可恢复，不涉及清理数据或卸载。

具体规则以 [Git工作流](../git-workflow.md) 为准。
