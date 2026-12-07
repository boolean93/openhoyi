# 首页 3 步配对引导仅限首次新用户 & 隐藏空「上一杯」快捷槽位

- 需求与范围：
  1. 首页顶部的「尚未连接咖啡机 · 3 步快速配对」卡片仅面向从未连接过咖啡机的新用户展示；曾经成功连接过咖啡机的用户（即便当前未连接、休眠或断开）不再展示该卡片。
  2. 首页快捷槽位中的「上一杯」在无使用记录（`HomeLastCurve.Empty`）时隐藏，避免在预设 A–D 下方留出空的「尚无使用记录」卡片；有记录后正常展示「复用上一杯」。
- 来源分支/基线提交：`develop`（基线 `e5023b1a`）。
- 工作分支：`fix/home-onboarding-and-last-cup`（独立工作树 `/Users/boolean93/workspace/hoyi_app/openhoyi-home-onboarding-last-cup`）。
- PR 目标：`develop`。
- 改动文件与步骤：
  1. `CoffeeConnectionGuidance.kt`、`MobileService.kt`、`MockDeviceRuntime.kt`、`MainActivity.kt`、`HomeConnectBanner.kt`、`HomeFragment.kt`：在真机首次进入 `DeviceState.READY` 时于 `devices` 偏好同时记录 `coffeeEverConnected=true`（兼容既有已保存 `coffee` 地址的老用户）；`shouldShowHomeBanner` 增加 `hasConnectedCoffeeBefore` 门控，仅未连接过咖啡机的新用户展示 3 步快速配对横幅。Mock 模式用内存标记 `hasPairedCoffeeOnce` 区分首次配对前后，不修改 `devices` 偏好文件。
  2. `HomePresetGrid.kt`、`HomeFragment.kt`：支持动态控制是否渲染 `HomeDirectPresetSlots.LAST` 槽位；当 `lastCurveState == HomeLastCurve.Empty` 时隐藏「上一杯」卡片，有记录后恢复显示。
  3. 更新单测、仪器测试与脚本断言：`CoffeeConnectionGuidanceTest.kt`、`HomeDirectPresetSlotsTest.kt`、`HomePresetRowChecks.kt`、`MainNavigationChecks.kt`、`HomeWorkbenchChecks.kt`、`MachineLeverRecipeWindowChecks.kt`、`QuickCurveVisualChecks.kt`、`scripts/check_quick_curve_visual.py`、`scripts/test_quick_curve_visual.py`、`scripts/capture_home_viewports_ci.py`。
- 推送与合并：检查工作树 → 本地全量 verify 与测试编译 → 获确认后推送 `fix/home-onboarding-and-last-cup` 并通过 `./scripts/create-pr` 创建 PR → 等待 `branch-policy` 与 `verify` 通过后合并至 `develop`。
- 协议与设备风险：不修改任何 BLE 帧、GATT 队列、机器控制门禁、恢复记录持久化或停止逻辑；不操作真实硬件。
- 发布与升级边界：不发版，不改包名、签名或版本号；已有老用户因已存在 `devices["coffee"]` 升级后直接判定为连接过，无需数据迁移。
- 回退：常规 `git revert` 即可完整回退，不破坏任何既有持久化数据。

具体规则以 [Git工作流](../git-workflow.md) 为准。
