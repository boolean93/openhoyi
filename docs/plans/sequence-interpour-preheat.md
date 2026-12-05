# 多曲线编排段间按需临时预热（brewWait）修复规划

- 需求与范围：修复工作室模式（Studio Mode）下执行多曲线自动手冲（如粕谷哲十段萃 95°C）时，若机器全局锅炉设定温度与配方温度不一致（第 1 段靠 `brewWait` 临时预热启动），第 1 段结束后进入段间等待时未触发预热、第 2 段卡死在「等待锅炉回温至 95 °C」直至 90 秒超时的问题。采用用户确认的方案 2：**段间按需发 `0x11 brewWait(nextTargetC)` 临时预热，不改写用户全局锅炉设定温度**；并在手动停止、液重达标、超时中止或下一段派发失败时自动发 `brewWait(0)` 取消临时预热。同时对锅炉加热关闭与固件 1.1.4 `0x11` 96°C 上限做明确快速失败，避免无意义干等 90 秒。
- 来源分支/基线提交：`origin/develop`（`bc8db2fa`）。
- 工作分支：`fix/sequence-interpour-preheat`（独立工作树 `/Users/boolean93/workspace/hoyi_app/openhoyi-sequence-interpour-preheat`）。
- PR 目标：`develop`（遵循 [Git 工作流](../git-workflow.md) 与 [规划模板](task-template.md)）。
- 改动文件与步骤：
  - `mobile/src/main/kotlin/io/openhoyi/mobile/SequenceExecutionController.kt`：
    - 新增 `InterPourPreheatState`（`NONE` / `REQUESTING` / `ACTIVE` / `FAILED` / `UNKNOWN`）状态跟踪，严格限制每段最多派发一次 `brewWait`，`UNKNOWN` 立即转 `Phase.OUTCOME_UNKNOWN` 且永不自动重发；
    - 新增 `pendingInterPourPreheatTarget(...)`：在 Studio 模式 `Phase.RESTING` 下、非变温/非降温边界且满足安全条件时，若全局锅炉设定温度 ≠ 下一段目标温度或实测修正温度已偏离 `±1°C`，在段间滴滤期间尽早请求 `brewWait(targetC)`；
    - 更新 `evaluateRestTick(...)`：在 `REQUESTING` 期间阻塞并发下发 `0x02` 启动帧；在未达温且锅炉加热关闭、1.1.4 目标 > 96°C 或段间预热确定失败时提前明确中止；
    - 新增 `consumeInterPourPreheatForCancel()`，在 `markNextRunDispatched()` 重置本段预热状态。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/MobileService.kt`：
    - 在 `advanceSequence()` 的 `Phase.RESTING` 分支中按 `pendingInterPourPreheatTarget(...)` 触发 `dispatchSequenceInterPourPreheat(...)`，复用 `NativeDeviceHub.setBrewWait(targetC, beforeDispatch, done)`，并在前/后做完整会话、连接、空闲新鲜度、Studio 设置、加热开关、告警与所有权门禁校验；
    - 在 `stopShot()`、液重达标停杯、`RestTickAction.AbortFailed`、`dispatchRealSequenceSubPour()` 启动失败，以及 `setBrewWait(targetC)` 异步回调时序列已离开 `RESTING` 等全部退出路径上，通过 `cancelSequenceInterPourPreheat(...)` 发送 `brewWait(0)` 清理机器临时预热状态。
  - `mobile/src/test/kotlin/io/openhoyi/mobile/CurveSequenceTest.kt`：补充十段萃 Studio 模式段间按需触发 `brewWait`（含全局设定温度偏低提前预热、同温达标不冗余下发、每段最多一次、`REQUESTING` 串行保护、`UNKNOWN` 不重发并立即中止、`FAILED`/加热关闭/1.1.4 >96°C 快速中止、主动降温不误发预热及取消消费标记）等单测。
- 验证证据：本地运行 `:mobile:testDebugUnitTest`、`:mobile:testMockUnitTest`、`:mobile:lintDebug`、`scripts/git_policy.py branch` 及 `./scripts/create-pr --check-only` 对应完整检查；实机 Studio 模式十段萃回温与取消预热待真机验收（不以单测或 Mock 代替硬件验收）。
- 协议与设备风险：不改动 `protocol-core`、`device-session`、`bluetooth-android` 任何帧格式与门禁策略；段间预热与取消均复用既有 `DeviceSession.setBrewWait(targetC)` / `setBrewWait(0)` 与 `CoffeeDeliveryKind.PREHEAT` / `PREHEAT_CANCEL`，不修改用户全局 `brewTemperatureC`，未确认写入（`OperationResult.Unknown`）不自动重发并立即停止后续自动段。
- 发布与回退：本修复合入 `develop`，不触发正式发布；如需回退，直接 revert 本 PR 提交即可恢复原逻辑，无持久化存储格式变更。
