# 修复被动曲线 ID 的 `ShotSeries.isPassive` 默认标记

## 问题

- PR #234 将 `MobileService.manualChartIdentity` 从判断 `series.curveId == "manual"` 改为判断 `series.isPassive`，以兼容绑定了配方名称的右拨杆自动萃取。
- 当调用方以被动曲线 ID（如 `"manual"` 或 `ShotHistory.LEVER_AUTO_CURVE_ID`）调用 `ShotSeries.begin(...)` 但未显式传 `passive = true` 时（例如 `ManualLiveNavigationChecks` 在 `clock == null` 路径下），`series.isPassive` 为 `false`，导致 `service.manualChartIdentity` 返回 `null`，`MainActivity.presentManualExtraction` 拒绝进入实时曲线页，使 `Verify Mock lifecycle` 在 `ManualLiveNavigationChecks` 超时失败。

## 方案

1. `ShotSeries.begin(...)` 在设置 `elapsedPassive` 时统一兼容被动曲线 ID：`passive || (curveId != null && ShotHistory.isPassiveCurveId(curveId))`。
2. `ManualLiveNavigationChecks` 的 `clock == null` 路径也显式传入 `passive = true`。
3. 在 `ShotSeriesTest` 补充单测覆盖 `"manual"`、`LEVER_AUTO_CURVE_ID`、普通 App 配方 ID 与显式 `passive = true` 场景。

## 验收

- 本地通过 `:mobile:testMockDebugUnitTest`（含 `ShotSeriesTest`）和 `:mobile:compileMockAndroidTestKotlin`。
- 推送并通过 `./scripts/create-pr` 前置检查与 PR 必需 CI，合入 `develop` 后验证 `Verify Mock lifecycle` 等四项检查全部通过。
