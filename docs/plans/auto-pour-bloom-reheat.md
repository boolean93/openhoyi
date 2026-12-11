# 自动手冲「萃-闷蒸」接力激进回温规划

- 需求与范围：针对自动手冲（如「浅烘五段自动手冲」5×45 mL · 93 °C · 30 s 周期）在工作室模式下，每段停水退回待机后固件切回保守 PI（`Kp=5, Ki=2, limit=10`，87.5→92 °C 仅约 19–27% 加热功率）导致段间静置被迫拉长至 29–34 s 的问题，在不修改原厂固件、不放宽底层协议门禁、也不降低预设流速（保留 4.0 mL/s）的前提下，利用固件原生曲线内 `bloom`（`state 2` 停泵但维持 `run_state == 2` 激进萃取 PI `Kp=20, Ki=100, limit=15`）将同温/升温段间静置折叠进当前段 `0x02` 帧内，使回温速率提升约 3 倍并精准贴合 30 s 节奏。
- 来源分支/基线提交：`origin/develop`（`e1cb41cf`）。
- 工作分支：`feature/auto-pour-bloom-reheat`（独立工作树 `/Users/boolean93/workspace/hoyi_app/openhoyi-auto-pour-bloom`）。
- PR目标：`develop`（遵循 [Git工作流](../git-workflow.md) 与 [任务规划模板](task-template.md)）。
- 改动文件与步骤：
  - `mobile/src/main/kotlin/io/openhoyi/mobile/CurveSequenceDocument.kt`：在 `PlannedRun` 新增 `hasInCurveRestBloom` 标记；`Mode.AUTO_POUR` 编译器对非末段且下一段不降温（`nextTempC >= tempC`）的注水段，扣除 4 s 切换余量（`BLOOM_HANDOVER_SECONDS`）后把剩余静置秒数编译为 `preinfusionSeconds`（`firstFlowTenths = waterMl * 10`、`secondFlowTenths = 10`、`maximumWaterMl = waterMl`、`target2 = 10`），降温段与末段维持 `preinfusionSeconds = 0`；保持 `buildRuns().size == c.pours` 以确保界面、图表与分享卡 1:1 兼容。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/SequenceExecutionController.kt`：跟踪单段是否已观测到 `bloom`（`frame.brewWait`）；在 `liveStatus` 中将曲线内 `bloom` 无感投影为 `Phase.RESTING` 静置倒计时，同时保持内部 `phase == Phase.POURING` 确保手动停止仍向设备发送真实 `stop()` 指令；若本段已观测到 `bloom`，`ENDED_OBSERVED` 后采用 `POST_BLOOM_SETTLE_SECONDS = 1` 短防抖而非重复叠加 4 s，精准踩点周期。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/MobileService.kt`：序列启动时传 `0` 给 `beginBrewFeedback` 的 `preinfusionSeconds`，避免曲线内 `bloom` 干扰既有单杯意式音频反馈计时。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/MockDeviceRuntime.kt`：在序列模拟模式下完整仿真 `preinfusionSeconds > 0` 的 `bloom` 阶段（`statusBits = 96`、`flow = 0`、持续滴滤），与真实 1.1.4 固件状态位对齐。
  - `mobile/src/test/kotlin/io/openhoyi/mobile/CurveSequenceTest.kt`：更新 `AUTO_POUR` 编译断言，并新增浅烘五段 `bloom` 接力编译、控制器无感静置投影、停止发真实 `stop()`、`POST_BLOOM_SETTLE_SECONDS` 周期对齐及 `MockDeviceRuntime` 仿真单测。
- 推送与合并：检查工作树 → 本地验证（含 `./scripts/create-pr --check-only`） → 普通推送工作分支 → 通过 `./scripts/create-pr` 提交 PR → 等待 `branch-policy`、`verify` 通过后合并；合并后按规则跟进 `develop` 预发布链路。
- 验证证据：
  - Unicorn Cortex-M3 虚拟机直跑原厂 `1.1.4.bin`（`0x0800FE5E` / `0x0800E384` / `0x0800BFFC`）验证本次实际生成的 20 字节帧 `02575D002D8F280A000001C200000A0000000041`：`state 1` 跳过 `total` 注满 45.279 mL，`state 2` 停泵 15 s 激进 PI 占空比 `100% → 84% → 52%`（87.5→92 °C 仅需 11.6 s，较待机 38.4 s 提速 3.3 倍），`state 3` 瞬停额外出水 `0.000 mL`。
  - 本地 Gradle `:mobile:testDebugUnitTest`、`:mobile:testMockUnitTest`、`:mobile:lintDebug` 全部通过（`BUILD SUCCESSFUL`，107 tasks）；`androidTest` 静态核对确认未触及 `AUTO_POUR` 序列与音频计时断言；`./scripts/create-pr` 完整校验待提交后运行并附入 PR 正文。
- 协议与设备风险：零修改 `protocol-core`、`device-session` 与 `bluetooth-android`；全部编排帧均通过既有 `CustomCurveStartPolicy` 与 `CustomCurveFirmwarePolicy`（1.1.3–1.1.6）；`maximumWaterMl == waterMl` 不引入 0 水量或无上限风险；曲线内 `bloom` 期间机器处于开启萃取态，手动停止仍按既有路径发送 `stop()`；超过 15 s 的单段曲线按原厂固件既定规则会给机身总杯数 `+1`；虚拟机验证不代替真实物理咖啡机的硬件验收（`state 2→3→9` 10 ms 过渡水泵微抖与实机热过冲需真机实测确认）。
- 发布：不发版（仅合入 `develop` 供后续自动测试版验证，不涉及正式版/RC）。
- 回退：直接 revert 本 PR 提交即可恢复原无 `bloom` 编排行为；无持久化存储或 JSON Schema 变更，不影响既有数据与设备未知记录。
- 未完成与阻塞：真实物理 HOYI 咖啡机端到端五段手冲实测（实测段间实际静置时长、水温过冲幅度与 `state 3` 瞬停水泵表现）待本 PR 合入出测试包或真机实测补齐。
