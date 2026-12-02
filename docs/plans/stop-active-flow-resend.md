# 停机后持续出水时的有限次自动补发

- 需求与范围：线上诊断日志（固件 `1.1.4`，`Espresso浅烘`）复现了目标重到达 `45.03 g` 时 `02 00 07 00 00` 写入返回 GATT `status=0`、但咖啡机未停水且持续每 `200 ms` 上报 `0x80`（`valveOpen=true`）的场景。用户确认在**仅限停机帧**的窄边界内增加活跃出水证据驱动的有限次补发，避免单包在咖啡机透传/串口侧丢失后过萃；本次不改曲线详情 UI 或任何其他命令。
- 来源分支/基线提交：`origin/develop` @ `777f1add`
- 工作分支：`fix/stop-active-flow-resend`
- PR 目标：`develop`
- 改动文件与步骤：
  1. `device-session/src/main/kotlin/io/openhoyi/session/ExtractionController.kt`：增加 `StopResendEvent` 与活跃出水停机补发门禁。仅当 `state == ExtractionState.STOP_REQUESTED`、`coffee.ready`、上一次停机写已 `OperationResult.Success`（`stopWrittenAt != null`）、收到新鲜且严格更新于先前活跃时间的 `ExtractionTelemetry(valveOpen = true)`（含闷蒸中 `0x60`，排除关阀 `0x00`/`0x20`）、满足 `receivedAtMs - stopWrittenAt >= 200 ms`、仍在初始停机确认窗（`clock() - firstStopWrittenAt < 2_000 ms`）内且自动补发次数 `< 3` 时，保留原 `stopReason` 补发一次 `coffee.stop`。静默、断连、写失败/写未知、迟到旧帧、已转 `0x40` 待机、`STARTING`/`OUTCOME_UNKNOWN` 均绝不自动补发。
  2. `bluetooth-android/src/main/kotlin/io/openhoyi/bluetooth/NativeDeviceHub.kt` & `mobile/src/main/kotlin/io/openhoyi/mobile/MobileService.kt`：透传只读 `onStopResend` 观测回调，记录 `shot.stop_resend` 结构化诊断日志（不改变任何 BLE/GATT/队列门禁，也不把补发日志误报为通信错误）。
  3. `device-session/src/test/kotlin/io/openhoyi/session/ExtractionStopActiveFlowResendTest.kt`：覆盖正常停机在途帧不误补、迟到旧帧不误补、静默/断连/写失败/写未知不补发、`>= 200 ms` 持续出水补发 1–3 次后正常待机结束、保留原始 `stopReason`、超过上限与 2 s 窗口停止补发并在超时后转 `OUTCOME_UNKNOWN`、随后显式 `manualStop` 仍可重新停机等边界。
- 推送与合并：检查工作树 → 本地 JVM 单测与相关编译校验 → 独立只读代码审查 → `./scripts/create-pr` 提交 PR → 等待 `branch-policy` 与 `verify` 两项必需检查通过。具体规则见 [Git 工作流](../git-workflow.md)。
- 验证证据：执行 `device-session` 完整单测、`bluetooth-android` 编译、`mobile` 相关单测及独立代码审查；单测/模拟写入不等同真实硬件物理停水，真机硬件验证留待后续实机观察。
- 协议与设备风险：不修改停机帧编码（仍为 `02 00 <slot> 00 00`）、写端点、`OutboundWritePolicy`、`GattQueue` 或任何非停机命令的“不自动重发”约束；仅对幂等安全停机帧在明确观测到机器持续上报 `0x80 (valveOpen=true)` 时最多补发 3 次（每次写成功才推进确认窗，写失败/写未知立刻转 `OUTCOME_UNKNOWN`），总等待时间受 `2 s` 补发窗与 `5 s` 确认超时严格封顶。不清除任何历史或未知记录。
- 发布：不发版、不改包名/签名/版本号。
- 回退：直接回退本 PR 即可恢复原单次停机行为；无持久化 schema 或用户数据变化，不卸载、不清历史或未知记录。
- 未完成与阻塞：缺少真实咖啡机在透传丢包瞬间的实机复现验证，需后续在真机日志中确认 `shot.stop_resend` 实际表现。
