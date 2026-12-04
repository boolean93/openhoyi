# 修复 Mock lifecycle 导航测试以适配萃取中导航锁定

- 需求与范围：PR #235 合入 `develop`（`52ffa567`）后，受保护分支推送检查 `Verify Mock lifecycle`（run `47388242992`）在 `MainNavigationChecks` 失败。排查发现两处测试滞后：
  1. `checkHistoryBrowser` 关闭 `LegacyHistoryActivity` 后直接同步断言 `host.active("root:HISTORY")`，在 AVD 上窗口尚未完成 `RESUMED` 恢复时偶发竞态失败。
  2. `MainNavigationChecks` 与 `scripts/check_mock_lifecycle.sh` 仍沿用 PR #235 之前的旧假设（在 `ExtractionState.RUNNING` 期间切去首页、曲线、历史、豆子页并断言 `MAIN_HOME_720_GEOMETRY_PASS state=running`），与「萃取进行中锁定在实时曲线页」的新规则冲突。
- 来源分支/基线提交：`develop`（`52ffa567`）
- 工作分支：`fix/lifecycle-nav-lock-checks`
- PR目标：`develop`
- 改动文件与步骤：
  - `mobile/src/androidTest/kotlin/io/openhoyi/mobile/MainNavigationChecks.kt`：关闭 `LegacyHistoryActivity` 后增加有界等待恢复 `root:HISTORY`；在 `RUNNING` 期间改为验证 `extractionNavigationLocked == true`、拦截 4 个标签页切换与 Back 键，并输出 `MAIN_EXTRACTION_NAV_LOCK_PASS locked=true tabsBlocked=4 backBlocked=true`；停机回到空闲后验证立即解锁且保留 `BeanInventoryFragment` 实例。
  - `scripts/check_mock_lifecycle.sh`：将过期的 `MAIN_HOME_720_GEOMETRY_PASS state=running` 断言替换为 `MAIN_EXTRACTION_NAV_LOCK_PASS locked=true tabsBlocked=4 backBlocked=true`。
- 推送与合并：通过 `./scripts/create-pr` 完成本地全量检查并创建 PR，待远端 `branch-policy` 与 `verify` 通过后合入 `develop`，随后确认 `develop` 四项推送检查及自动测试版 APK 发布。
- 协议与设备风险：仅修改 Mock 自动化导航测试与校验脚本，不触碰任何业务/协议/BLE 逻辑。
- 发布与回退：合入 `develop` 后触发自动测试版发布；回退直接 revert 本 PR 即可。

具体规则以 [Git工作流](../git-workflow.md) 为准。
