# 多段手冲段间流速曲线连续性修复规划

- 需求与范围：修复平板实测多段自动手冲（如五段/十段自动手冲）时，段与段之间的绿色流速曲线（`流速 g/s`）反复断裂成孤立圆点、毛刺与空白的问题。包含两处同源修复：（1）`CupFlowProjection` 区分真实去皮/抬杯重置与段间慢滴时的微小电子秤抖动，避免 `±0.1 g` 级别回落清空 1 秒滑窗输出 `null`；（2）`SequenceExecutionController` 与 `MobileService` 在首段开阀后，将段尾关阀收尾帧、下一段开阀前过渡帧及 `RESTING` 阶段偶发的 `ExtractionTelemetry` 统一投影为连续滴滤状态（`statusBits = 64`、累计水量连续不回跳且不重复累计）。
- 来源分支/基线提交：`origin/develop`（`000963d9`）。
- 工作分支：`fix/sequence-interpour-flow-continuity`（独立工作树 `/Users/boolean93/workspace/hoyi_app/openhoyi-sequence-flow-continuity`）。
- PR 目标：`develop`（遵循 [Git 工作流](../git-workflow.md) 与 [规划模板](task-template.md)）。
- 改动文件与步骤：
  - `mobile/src/main/kotlin/io/openhoyi/mobile/CupFlowProjection.kt`：将重量重置判定收紧为单步或 1 秒滑窗内回落 `>= 1.00 g`，或从 `> 0.80 g` 归零至 `<= 0.50 g`；微小电子秤抖动保留 1 秒滑窗并将微负噪声钳位为 `0.0 g/s`。不改动原始秤样本与控停逻辑。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/SequenceExecutionController.kt` & `mobile/src/main/kotlin/io/openhoyi/mobile/MobileService.kt`：跟踪 `hasObservedBrewingFrame`，在首段开阀后将段尾关阀、下段开阀前过渡帧以及 `RESTING` 阶段偶发的 `ExtractionTelemetry` 统一投影为连续滴滤帧（`statusBits = 64`、压力/泵流归零、累计水量连续），不影响首段开阀前门禁与阶段标记。
  - `mobile/src/test/kotlin/io/openhoyi/mobile/CupFlowProjectionTest.kt` & `mobile/src/test/kotlin/io/openhoyi/mobile/CurveSequenceTest.kt`：补充段间微小抖动连续归零、真实去皮/抬杯断线、段尾/段首过渡帧与 `RESTING` 异常帧下 5 条曲线单段连续及阶段标记准确性单测。
- 验证证据：本地运行 `./scripts/create-pr` 完整 verify 检查（含 `:mobile:testDebugUnitTest`、`:mobile:testMockUnitTest`、`:mobile:lintDebug`、构建与分支规则校验）；平板真机重跑多段手冲画面待合入后或本地打包实测确认。
- 协议与设备风险：不改动 `protocol-core`、`device-session`、`bluetooth-android` 任何 BLE 报文格式、控停门禁或设备写入逻辑；`ExtractionController` 仍消费原始设备帧，`CupFlowProjection` 仅用于显示层投影。
- 发布与回退：本修复合入 `develop`，不触发正式发版；如需回退，直接 revert 本 PR 提交即可恢复原行为，无持久化存储格式变更。
