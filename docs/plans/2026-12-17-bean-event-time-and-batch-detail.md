# 豆子库存扣除时间记录、批次详情重做与投粉回执优化

- 需求与范围：
  1. 在 `BeanInventory`（`bean_inventory_v1.bin` 二进制格式 v2，向下兼容无损读取 v1 旧数据）中为每条库存流水事件（入库/消耗/调整）持久化记录发生时间 `occurredAtEpochMs`，并在 `BeanPreparation.confirm` 扣豆时写入对齐的扣除时间（幂等重试保留原时间）。
  2. 在全部同义 UI 入口同一行紧凑展示时间：豆子库存页（`BeanInventoryFragment` / `BeanInventoryActivity`）与批次详情页（`BeanBatchActivity`）的「最近流水」4 列同行（类型/变更/时间/调整原因），库存流水全屏页（`BeanLedgerActivity`）横屏 6 列同行、竖屏批次与时间同行，所有行点击弹窗精确到秒；投粉确认回执（`DoseBalanceView`）同行展示扣减时间。
  3. 重做批次详情页（`BeanBatchActivity`）：顶部通栏点阵数字总览卡（剩余重量/初始重量点阵化 + 胶囊进度条 + 已用克数），平板横屏下方左右双栏（左：批次信息与风味合体卡；右：最近流水完整白卡，最多 5 条），手机竖屏自动上下堆叠；同步将 `DoseBalanceView` 扣减前后库存升级为点阵数字，合并 `BeanPreparationActivity` 左右两栏批次号到豆款同行并优化右侧卡片分组。
  4. 修复同排/同组主次按钮高度不一致：在 `TaskProductFormStyle.footer` 自动将同排主次按钮统一对齐到行内最大 `minHeight`（`56dp`）与一致水平内边距，并同步对齐豆子库存页与投粉确认页操作按钮高度。
- 来源分支/基线提交：`develop` (`e90eb4a9`)
- 工作分支：`feature/bean-inventory-event-time`
- PR目标：`develop`
- 改动文件与步骤：
  - `bean-core`: `Inventory.kt`, `InventoryChecks.kt`
  - `mobile`: `BeanPreparation.kt`, `BeanScreenUi.kt`, `DoseBalanceView.kt`, `BeanInventoryFragment.kt`, `BeanInventoryActivity.kt`, `BeanBatchActivity.kt`, `BeanLedgerActivity.kt`, `BeanPreparationActivity.kt`, `TaskProductFormStyle.kt`, `values/advanced_beans.xml`, `values-en/advanced_beans.xml`, `values/advanced_dose.xml`, `values-en/advanced_dose.xml`, `BeanPreparationTest.kt`, `BeanWorkflowVisualMigrationChecks.kt`
- 推送与合并：检查工作树 → 本地 `./scripts/create-pr --check-only` 全套验证 → 普通推送工作分支 → `./scripts/create-pr` 创建到 `develop` 的 PR → 等待 `branch-policy` 与 `verify` 通过后合并；合并后按规则跟进 `develop` prerelease 链路。
- 验证证据：
  - 本地运行 `./scripts/create-pr --check-only`（涵盖 `:bean-core:verify`、JVM 单元测试、`assembleMock`/`assembleDebug`、`lintDebug`、中英双语资源校验与仓库策略测试）及 `:mobile:compileMockAndroidTestKotlin`。
  - 平板 `io.openhoyi.mobile.mock`（`versionCode=284`）覆盖安装实测：确认旧版 v1 库存无损保留、新扣豆落盘时间戳、全部 5 处同义入口单行展示、点阵数字、批次详情双栏重构与同排按钮等高对齐。
  - CI `Verify Mock lifecycle` 与 `Verify Mock upgrade data` 将在合并到 `develop` 后由 GitHub Actions 设备测试执行。
- 协议与设备风险：不涉及咖啡机/电子秤 BLE 协议帧、设备队列、写门禁、未确认写入记录或真实机器操作；仅涉及本地 `bean_inventory_v1.bin` 存储格式 v1→v2 向下兼容升级与豆子相关本地 UI。
- 发布：本次 PR 不直接发正式版，合入 `develop` 后走既有 Develop 自动预发布链路；本地验收仅覆盖安装标准 Mock 包（沿用 `versionCode=284` 原签名保留数据）。
- 回退：通过 `git revert` 回退 PR 即可；需注意已写入 v2 格式的本地 `bean_inventory_v1.bin` 不应由旧版 v1 二进制直接降级覆盖，回退或排查不得通过卸载或清除本地记录代替恢复。
- 未完成与阻塞：无阻塞项；合入 `develop` 后待 CI `Verify Mock lifecycle` / `Verify Mock upgrade data` 通过。
