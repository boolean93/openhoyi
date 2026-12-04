# 右拨杆自动萃取识别、自动去皮与目标液重停机

- 需求与范围：用户反馈拉动机器右拨杆时，App 一律按「机器手动萃取」只记录不按液重停机。基于固件 1.1.4/1.1.5 反汇编（`0x0800FC6C–0x0800FCDA`、`0x0800F074`、`0x08010376`）与官方 App 1.3.4 对比分析：`0x80` 实时帧 `b[2]`（`slotOrPhase`）为 `9` 时表示右拨杆触发的机内自动配方（槽位 0，物理拨杆已回中），`6/7` 表示左拨杆手动无级调压/流；且发送 5 字节 `CoffeeCommands.stop(7)`（`02 00 07 00 00`）可停止右拨杆萃取。本次实现：
  1. `PassiveShotDetector` 区分 `Kind.RIGHT_LEVER_AUTO`（连续两帧 `slotOrPhase == 9`）与 `Kind.MANUAL`（`6/7` 或其他，若后续活跃帧报 `6/7` 立即保守降级为 `MANUAL`）。
  2. `MachineLeverRecipeStore.Snapshot` 向后兼容持久化 `targetHundredthsGram` 与 `compensationHundredthsGram`（按咖啡机 MAC 隔离，仅限本 App `SENT` 快照）。
  3. 新增纯策略状态机 `RightLeverAutoController`：对同机 `SENT` 快照做轻量一致性校验（比对 `0x80` 模式位与 `b[12]` 配方温度，冲突立即停用自动按重停机，把本杯名称与历史归属回退为通用「右拨杆自动萃取」，并在实时萃取页顶部展示非阻塞、不自动消失的轻量提示条（可按本杯手动点「知道了」关闭），同时将「工具 → 实时状态」角标提升为提醒级）；满足同机 `SENT` 快照目标液重 > 0、无冲突、电子秤就绪时，在 1.5s 发一次自动去皮，锁零点基线（2.5s 兜底基线、5s 内迟到归零修正），满 7s 且新鲜净重+补偿达到目标时单次下发 `CoffeeCommands.stop(7)`。
  4. 右拨杆自动萃取期间，首页与萃取页显示红色「停止」按钮（手动发 `02 00 07 00 00`），并按同机 `SENT` 快照展示「配方名（拨杆）」或未配置时的「右拨杆自动萃取」；左拨杆（`6/7`）仍严格保持只记录、隐藏停止按钮、不发送任何控制指令。
- 来源分支/基线提交：`develop`（`6aaf3461`）
- 工作分支：`feature/right-lever-auto-stop`
- PR目标：`develop`
- 改动文件与步骤：
  - `device-session/src/main/kotlin/io/openhoyi/session/PassiveShotDetector.kt` & `PassiveShotDetectorTest.kt`：区分 `RIGHT_LEVER_AUTO`（`slotOrPhase == 9`）与 `MANUAL`。
  - `device-session/src/main/kotlin/io/openhoyi/session/RightLeverAutoController.kt` & `RightLeverAutoControllerTest.kt`：实现右拨杆冲突检测、自动去皮/基线锁定与单次目标液重停机策略及单测。
  - `bluetooth-android/src/main/kotlin/io/openhoyi/bluetooth/NativeDeviceHub.kt`：增加 `stopRightLeverAutoShot`，复用 `DeviceSession.stopExtraction(7, expectedAddress, done)`。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/MachineLeverRecipeStore.kt` & `MachineLeverRecipeStoreTest.kt`：向后兼容持久化 `targetHundredthsGram` 与 `compensationHundredthsGram`。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/ShotHistory.kt` & `ShotHistoryTest.kt`、`ShotSeries.kt`、`ShotDisplayTitle.kt`、`AutomaticShotReview.kt`、`MobileApplication.kt`、`MainActivity.kt`：支持 `slot == 9` 与 `lever-auto` 身份、不污染 App 曲线使用账本、保留被动导航自动跳转。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/MobileService.kt`：串联右拨杆识别、自动去皮、目标液重停机与手动停止。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/ExtractionFragment.kt`、`HomeFragment.kt`、`HistoryBrowser.kt`、`HistoryDetailContent.kt`、`ShotPrintActivity.kt`、`BrewReviewActivity.kt`、`values*/machine_lever_recipe.xml`：更新右拨杆名称、状态提示与停止按钮展示。
- 推送与合并：检查工作树 → 本地全量 verify → 推送工作分支 → 通过 `./scripts/create-pr` 创建 PR → 等待 `branch-policy` 与 `verify` 通过后合并。
- 验证证据：待执行本地 verify（含协议、会话、蓝牙、移动端单测、构建、资源检查与 lint）后回填。
- 协议与设备风险：
  - 停机帧复用既有 `CoffeeCommands.stop(7)`（5 字节 `02 00 07 00 00`，已在 `OutboundWritePolicy` 白名单内并与官方 1.3.4 `startTempChart(7, {}, 0)` 及固件 1.1.4 `0x08010376` 逐字节核对）。
  - 电子秤去皮复用现有 `hub.tareScale`（含 `StandaloneTare` 持久门禁）；停机单次发送，未知结果绝不自动重发，保持显式告警。
  - 左拨杆（`slotOrPhase == 6/7`）严禁去皮与停机，且运行中若收到 `6/7` 活跃帧立刻降级为手动模式并解除控制。
  - 硬件验证边界：固件 `b[2] == 9` 与 `0x02` 停机目前基于 1.1.4 静态反汇编与官方 1.3.4 源码证据，尚待真实咖啡机右拨杆日志与真机停水验收，不得将本轮离线单测等同于物理停水验收。
- 发布：不发版。
- 回退：直接 revert 本 PR 提交即可；`MachineLeverRecipeStore` 向后兼容旧记录，`ShotHistory` 中已写入的 `slot == 9` 记录回退旧版本时会在解码行级被忽略而不破坏其余历史，且不会清除未知设备操作记录。
- 未完成与阻塞：待真机右拨杆抓包确认 `b[2] == 9` 在 1.1.3/1.1.4/1.1.5 的一致表现，以及真机实测 `02 00 07 00 00` 停水与自动去皮时序。

具体规则以 [Git工作流](../git-workflow.md) 为准。
