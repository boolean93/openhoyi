# 杯数重置确认同步与恢复提示清除死锁修复规划

- 需求与范围：
  1. 解除持久化 `CUP_RESET` / `SETTING` 恢复提示在重启或重连后因仅收到启动阶段 `0x83 0x01`（`preheatSettingsBaseline`）而 `latestOrdinaryCoffeeSettings == null` 导致的“清除提示”死锁；保留同连接禁止用旧启动帧清除的安全门禁。
  2. 在杯数重置命令 `0A01A5A500` 写入成功并观察到新待机帧 `IdleTelemetry(cupCount = 0)`、但尚未收到重置后 `Settings(0x83 0x01)` 时，向当前已认证连接补发一次有界认证时间同步（`0x01`），避免固件 `1.1.4` 等不主动推送 `0x83 0x01` 的设备在重置后必现超时残留。
- 来源分支/基线提交：`develop` (`03471693`)
- 工作分支：`fix/cup-reset-recovery-deadlock`
- PR目标：`develop`
- 改动文件与步骤：
  1. `device-session/src/main/kotlin/io/openhoyi/session/ManualRecoverySettingsEvidence.kt`：抽取手动清除恢复提示时的 `Settings` 回读证据校验逻辑，区分同连接与新连接/重启场景。
  2. `device-session/src/main/kotlin/io/openhoyi/session/CupResetTracker.kt`、`MachineWriteDispatchPermit.kt`、`DeviceSession.kt`、`bluetooth-android/src/main/kotlin/io/openhoyi/bluetooth/NativeDeviceHub.kt`：增加单次有界 `CupResetSettingsRefresh` 门禁与认证同步触发入口（不重发 `0x0A`、不以写成功代替回读确认）。
  3. `mobile/src/main/kotlin/io/openhoyi/mobile/MobileService.kt`：接入 `ManualRecoverySettingsEvidence` 解除 `CUP_RESET` / `SETTING` 重连或重启后的清除死锁，并在 `WAITING_ZERO` 收到新 `Idle(0)` 时触发单次杯数重置设置同步。
  4. 新增 `device-session` 单元测试覆盖手动清除证据边界、固件 `1.1.4` 真实重置序列回放与 `CupResetSettingsRefresh` 门禁。
- 推送与合并：检查工作树 → 本地验证 → 普通推送工作分支 → `./scripts/create-pr` 创建 PR → `branch-policy`、`verify` 两项 PR 必需检查通过 → PR 合并。合并后 `develop` push 的 `lifecycle`/`upgrade` AVD 只作发布/验收证据，不阻塞 PR；日常 PR 不运行 AVD。
- 验证证据：执行相关模块单测、`./scripts/create-pr --check-only` 与独立只读代码审查；记录实际命令、结果及未测范围（未连接真实 HOYI 硬件）。
- 协议与设备风险：
  - 不更改任何命令字节编码（仍使用既有 `0x0A01A5A500` 与 `0x01` 认证时间同步帧）。
  - 单次有界同步仅在 `0x0A` GATT 写入成功且收到重置后新 `Idle(0)`、仍处于 `WAITING_ZERO`、同连接同地址无萃取/其它写入冲突时触发一次；消费后清空，不重试 `0x0A`，不提前清除恢复记录。
  - 手动清除恢复提示仍要求原咖啡机 MAC、清醒新鲜待机帧、`Settings` 与 `Idle` 新鲜且杯数一致；同连接仍拒绝启动阶段旧 `Settings` 基线。
- 发布：不发版（合入 `develop` 后由既有 CI 自动构建开发版供验证）。
- 回退：代码可直接 revert；不改动持久化格式，保留既有未知记录与恢复状态，不以卸载或清数据代替恢复。
- 未完成与阻塞：无真实 HOYI 固件 `1.1.4` 实机回放；合并前完成单元/回放测试与独立代码审查，合入后由真机复测确认。

具体规则以 [Git工作流](../git-workflow.md) 为准。
