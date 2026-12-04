# 曲线萃取页顶部状态栏常驻显示实时冲煮温度

- 需求与范围：在曲线萃取页（`ExtractionFragment`）顶部状态栏 `配方名 | 状态 | 计时` 后常驻展示机器当前实时冲煮温度（单位 `°C`，一位小数，与首页表盘同口径），使待机尚无曲线数据、刚萃完保留上一杯曲线、回温阶段及紧凑竖屏手机等场景下都能直接看到实时机温，且不与底栏曲线数据语义冲突、不挤占图表高度。
- 来源分支/基线提交：`develop` / `131464dc`。
- 工作分支：`feature/extraction-live-temp`；PR 目标：`develop`。
- 改动文件与步骤：
  - 新增 `mobile/src/main/kotlin/io/openhoyi/mobile/ExtractionHeaderTemperature.kt`：统一格式化新鲜遥测帧（`IdleTelemetry` / `ExtractionTelemetry`）的实时冲煮温度，帧缺失或过期时回退为 `— °C` 并标明不可用状态。
  - 更新 `mobile/src/main/kotlin/io/openhoyi/mobile/ExtractionFragment.kt`：在顶部状态栏加入 `compactTemperature`（`product/extraction/live-temperature`，17sp/500 字重、等宽数字 `tnum`、同款竖线分隔，不可用时降为次要文字色，附带完整无障碍朗读标签）；横屏纳入 `headerWords` 宽度计算，竖屏状态元数据行改为可自动换行布局，避免窄屏或大字号截断。
  - 新增 `mobile/src/test/kotlin/io/openhoyi/mobile/ExtractionHeaderTemperatureTest.kt`：覆盖待机帧、萃取帧（含四舍五入）和空帧占位逻辑。
- 推送与合并：按 `docs/git-workflow.md` 常规推送分支并通过 `./scripts/create-pr` 完成本地全量检查与建 PR，等待精确 head 的 `branch-policy` 与 `verify` 全部通过后合并到 `develop`。
- 验证证据：
  - 单元测试 `ExtractionHeaderTemperatureTest` 及 `./scripts/create-pr` 全量本地检查（含模块单测、构建、Lint、本地化与配置校验）。
  - 小米平板 5 Pro（`M2105K81AC`）安装标准 Mock 包（`io.openhoyi.mobile.mock`）实拍验证 5 种视口：平板横屏（`1138×711dp`）、平板竖屏（`711×1138dp`）、手机常规竖屏（`393×851dp`）、手机紧凑窄竖屏（`360×640dp`）、手机横屏（`851×393dp`），均显示完整且未挤压图表。未进行真实硬件咖啡机连机测试。
- 协议与设备风险：纯 UI 只读展示，直接复用已做 1.5s 新鲜度过滤的 `LiveTelemetry.machine(...)` 遥测帧；不修改蓝牙协议、编码、设备写入、预热/萃取状态机、持久未确认记录或停止控制逻辑。
- 发布与回退：本次不发版；仅合入 `develop`。代码回退直接 revert 本 PR 即可，不涉及任何持久化数据结构或未知记录变更。
