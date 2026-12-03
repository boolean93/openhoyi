# 粕谷哲十段萃自动手冲曲线适配规划

- 需求与范围：调研粕谷哲十段萃（Tetsu Kasuya 10-Pour / THE NEO BREW，20g 粉 / 300mL 水 / 1:15 / 95–96°C / 极粗研磨 / 10×30mL，首段闷蒸周期 30s，第 2–10 段每 15s 注水一次），将其适配为 OpenHOYI 内置自动手冲预设「粕谷哲十段萃自动手冲」（`seq-preset-kasuya-ten-pour`，10×30mL、5.0 mL/s、95°C、首段 30s + 后续 15s、参考粉量 20.0g），并修复适配过程中发现的三项 10 段/高频周期边界问题：
  1. `CustomGroupConfig.steps` 上限从 8 提升至 10（`MAX_GROUP_STEPS = 10`），修复 9–10 段自动手冲点击编辑/复制或「展开为多曲线自由组合微调」时因 `Steps must be 1..8` 直接崩溃的问题；
  2. `SequenceExecutionController` 在 `AUTO_POUR` 固定周期模式（`cyclePeriodSeconds != null`）下，停水确认后仅以 `MIN_SETTLE_SECONDS`（4s）作安全底线并按 `currentPourStartedAtMs + cyclePeriodSeconds` 精准打拍，避免机器 ~3s 停水确认窗口叠加理论停顿造成 15s 高频十段累计漂移 ~27s；
  3. 补齐 `CurveSequencePresentation.howItRunsLines` 对独立首段闷蒸周期的展示，并为内置预设增加可选冲煮要点提示（`preparationNoteRes`），明确提醒十段萃需使用极粗研磨（参考 C40 40–45 格）与高流速滤杯防积水。
- 来源分支/基线提交：`develop` + `26438857`。
- 工作分支：`feature/kasuya-ten-pour`（独立工作树 `/Users/boolean93/workspace/hoyi_app/openhoyi-kasuya-ten-pour`）。
- PR目标：`develop`（遵循 [Git 工作流](../git-workflow.md) 与 [规划模板](task-template.md)）。
- 改动文件与步骤：
  - `mobile/src/main/kotlin/io/openhoyi/mobile/CurveSequenceCatalog.kt`：新增 `Preset.KASUYA_TEN_POUR` 与 `preparationNoteRes(...)` 查找辅助方法。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/CurveSequenceDocument.kt` 与 `CurveSequenceEditorActivity.kt`：统一 `MAX_GROUP_STEPS = 10`，修复 9–10 段自动手冲编辑加载与展开为多曲线组合的越界崩溃。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/SequenceExecutionController.kt`：修正 `AUTO_POUR` 周期模式停水后节拍计算，保留 `MIN_SETTLE_SECONDS` 安全底线同时消除高频多段漂移。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/SequenceWaveformView.kt`：在「运行方式与冲煮准备」中显示首段闷蒸周期与预设专属冲煮要点。
  - `mobile/src/main/res/values/strings.xml`、`localization/catalog/source.json`、`localization/catalog/en.json`、`mobile/src/main/res/values-en/strings.xml`：新增中英文本地化文案并重新生成英文资源。
  - `mobile/src/test/kotlin/io/openhoyi/mobile/CurveSequenceTest.kt`、`LanguageCatalogTest.kt`、`LanguageDraftTest.kt`、`ResourceMessageTest.kt`：补充十段萃编译/展开/15s 节拍抗漂移单测并同步资源计数。
- 推送与合并：检查工作树 → 本地验证 → 待用户确认后普通推送 `feature/kasuya-ten-pour` → 使用 `./scripts/create-pr` 创建目标为 `develop` 的 PR → 等待 `branch-policy`、`verify` 两项必需检查通过后合并。
- 验证证据：
  - 本地检查：已通过 `localization/tests`（25 tests）、`localization/validate_catalog.py`、`localization/android_resources.py --check`、`scripts/git_policy.py branch`、`:mobile:testDebugUnitTest`、`:mobile:testMockUnitTest`、`:mobile:lintDebug` 与 `localization/verify_apk_resources.py`（两包均匹配 4713 条资源）；将在创建 PR 前通过 `./scripts/create-pr` 执行完整 `scripts/verify-pr-checks full`。
  - 平板实机 Mock/Debug 验收（`M2105K81AC`）：同源码构建并验签（证书 SHA-256 `c0f426397c43ff9a8a4ecd3d1159b124584161b6163c375338e84ca6966a0f54`）覆盖安装 `io.openhoyi.mobile.mock`（`versionCode=170`，APK SHA-256 `43a6004ed9786e8e22d8df5b84e1d0ac3c59718ae13dc32d3e01654893934dc2`）与 `io.openhoyi.mobile`（`versionCode=210`，APK SHA-256 `4a05da7564537a0c72452fa66869241c84ff04270cc77d71effbc00166d0d43e`），保留原数据；在标准 Mock 上实测曲线库 10 脉冲波形与 `#1..#10` 步明细、首段闷蒸周期与极粗研磨要点展示、编辑打开十段预设无闪退以及无损展开 10 步多曲线组合。
- 协议与设备风险：不改动 `protocol-core` 蓝牙协议帧格式、不放宽 `CustomCurveStartPolicy` / `DeviceSession` 启动与安全门禁。十段萃每段均编译为合法的槽位 7 无压流量模式 `StartParameters`（30 mL、5.0 mL/s、95°C）；停水确认后仍强制满足 `MIN_SETTLE_SECONDS = 4s` 物理排空与泄压保护底线，异常/未知状态照常立即中止后续自动段、不自动重发。
- 发布：本 PR 合入 `develop` 后走既定 Develop 自动测试 APK 通道（待同 SHA 四项 push workflow 全绿后由 CI 自动预发布），不改动正式发布签名或 `main`。
- 回退：通过标准 revert PR 回退；不改动 `curve_sequences_v1.json` 既有 JSON schema 字段（仅放宽 `customGroup.steps` 上限 8→10，完全向下兼容），回退无需卸载或清理数据。
- 未完成与阻塞：物理咖啡机无压十段实冲的滤杯排空节奏与水温表现留待实机拆下接水盘手冲核验；PR 合并后继续跟踪 `develop` push 四项 CI 与 Develop 测试版 APK 自动发布。
