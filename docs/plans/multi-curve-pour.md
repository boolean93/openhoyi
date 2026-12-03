# 多曲线编排与自动手冲方案

- 需求与范围：针对 HOYI 固件单条自定义曲线最多仅支持 4 段萃取的硬件限制，在 OpenHOYI 原生实现「多曲线组合/循环编排」与「自动手冲（Auto Pour）」融合体系。提供两种统一编译为多步执行计划的配方模式：一是参数化「自动手冲」模式（配置注水段数、单段水量、首段闷蒸水量/时长、流速、注水周期、起始与后段变温、参考粉量与总液重截止，内置浅烘五段、四六法变温、深烘柔和、日常快冲预设及直观脉冲方波时间轴预览）；二是「多曲线自由组合与循环」模式（从曲线库选取多条子曲线，分别配置循环次数、段间滴滤等待秒数与整组循环）。深度融合进现有曲线库（新增「手冲编排」分类筛选、内置开箱即用的自动手冲模板、支持 JSON 导入导出分享、快捷槽位 A–D 绑定、最近使用、统一单杯历史记录与小票打印），并在编辑器与详情页内置高压意式电磁阀泄压破坏粉饼导致通道效应的物理风险检测与提醒。
- 来源分支/基线提交：`develop` + `585eae99`（`dev-210`）。
- 工作分支：`feature/multi-curve-pour`（独立工作树 `/Users/boolean93/workspace/hoyi_app/openhoyi-multi-curve-pour`）。
- PR目标：`develop`（遵循 [Git 工作流](../git-workflow.md) 与 [规划模板](task-template.md)，待用户验收确认后再推送与创建 PR）。
- 改动文件与步骤：
  - 新增 `CurveSequenceDocument.kt`：定义 `openhoyi.curve-sequence` 数据模型（`AUTO_POUR` 自动手冲参数与 `CUSTOM_GROUP` 多曲线步骤编排）、严格 JSON 编解码校验、指纹计算、>2.0 bar 高压泄压通道效应风险判定，以及将每段注水无损编译为合法的 HOYI 临时槽位 7 `StartParameters` 执行计划（`CurveSequencePlan`）。
  - 新增 `CurveSequenceStore.kt` 与 `CurveSequenceCatalog.kt`：独立原子文件存储 `curve_sequences_v1.json`（保留 `custom_curves_v1.json` 原格式零改动），支持保存、复制、导入冲突检测、删除与撤销恢复快捷槽位，并提供开箱即用的内置自动手冲模板。
  - 新增 `SequenceWaveformView.kt` 与 `CurveSequenceEditorActivity.kt`：自适应双栏/竖屏编排工作台（继承 `ThemedActivity`，接入 `PageBackdrop` 与应用三档字号），左侧实时绘制按真实时间比例展开的多脉冲流速/压力方波、变温标记与「运行说明与操作准备」，右侧提供免键盘 `−`/`+` 步进网格、烘焙度/冲法快捷预设及多曲线步骤编排器，并在 `AndroidManifest.xml` 注册。
  - 新增 `SequenceExecutionController.kt` 并接入 `MobileService.kt` 与 `MockDeviceRuntime.kt`：将多条子曲线执行与段间滴滤等待整合为单次连续冲煮（单一 `ShotHistory` 记录、连续累计水量与总用时的 `ShotSeries` 四维实时曲线、仅首段前执行一次电子秤去皮避免段间清零丢失前序液重、段间保留随时可点的红色停止按钮、异常/未知结果立即中止后续自动步骤）。
  - 更新 `CurveLibrary.kt`、`CurveCategoryFilter.kt`、`CurveFragment.kt`、`CurveActivity.kt`、`CurveRecipePlanView.kt`、`CurvePreviewMetrics.kt`、`CurveListRowSummary.kt`、`CurveShareActivity.kt`、`CurveImportActivity.kt`、`CurveImportPreviewActivity.kt`、`PresetSlots.kt`、`HomeLastCurve.kt`、`CurveUsageLedger.kt`、`ExtractionFragment.kt` 及中英文资源目录（`values/strings.xml`、`localization/catalog/source.json`、`localization/catalog/en.json`），完成全链路兼容与针对性单测。
- 推送与合并：检查工作树 → 本地验证（针对性单测、本地化校验、Lint 与 APK 构建）→ 平板标准 Mock（`io.openhoyi.mobile.mock`）覆盖安装、深浅色与壁纸视觉检查及完整流程录屏取证 → 待用户确认后普通推送 `feature/multi-curve-pour` 并通过 `./scripts/create-pr` 创建 PR 合入 `develop`。
- 验证证据：本地运行 `CurveSequenceDocumentTest`、`CurveSequenceStoreTest`、`SequenceExecutionControllerTest`、本地化校验、`:mobile:testDebugUnitTest`、`:mobile:testMockUnitTest`、`:mobile:lintDebug` 与 `:mobile:assembleMock` / `:mobile:assembleDebug`；在已连接平板（`M2105K81AC`，`io.openhoyi.mobile.mock`）实测曲线库筛选预览、自动手冲与多曲线组合新建保存、快捷槽位绑定、连续多段自动注水与滴滤倒计时、中途停止及历史复盘，并输出完整录屏。
- 协议与设备风险：不新增或改动 `protocol-core` 底层蓝牙指令格式，不放宽 `DeviceSession` 启动与安全门禁。每段注水均使用经 `CustomCurveStartPolicy` 校验的标准槽位 7 流量/低压启动帧；段间变温仅在机器处于清醒待机间隙时调用既有冲煮温度设置通道。任意子段写入失败、连接断开或进入 `OUTCOME_UNKNOWN` 时立即终止整个序列后续步骤，保留 `shotRecovery` 等未知状态记录，绝不自动重发或清除未知记录；明确禁用将多曲线序列写入硬件单槽拨杆配方。
- 发布：不发版、不打发布标签、不修改正式发布签名；平板本地验证沿用已装标准 Mock 的 `versionCode=170`。
- 回退：通过标准 revert PR 回退；多曲线编排使用独立 `curve_sequences_v1.json` 存储，不改动既有单曲线库 `custom_curves_v1.json` 与历史记录结构，回退无需卸载或清数据。
- 未完成与阻塞：本轮在标准 Mock 环境完成全流程交互与录屏验收；物理咖啡机多段排空滴滤与变温热惯性表现留待实机拆下接水盘无压手冲核验。
