# 电子秤与冲煮笔记页面视觉与文案重做

- 需求与范围：重做 Studio 模式下的电子秤页面（`ScaleFragment`、`ScaleActivity`、`ScaleVisualStyle`、`ScaleTrendPanel`、`ScaleTrendView`）与冲煮笔记页面（原「个人复盘」，`BrewReviewActivity`、`TaskReviewSections`），修复左栏构图断层、主角字号偏小、设备导航行居中错位、计时说明孤字折行、冲煮笔记顶/底栏照片模式背景断层、右栏卡片底部截断以及生硬工程腔文案；同步更新中英文资源与 `localization/catalog`。Classic 模式与现有业务/协议逻辑保持兼容。
- 来源分支/基线提交：`develop`（`4df85e49`）。
- 工作分支：`feature/scale-screen-redesign`。
- PR目标：`develop`。
- 改动文件与步骤：
  1. 电子秤页：在 `ScaleVisualStyle.kt` 新增 `ScaleStudioChrome` 统一 Studio 圆角卡片、壁纸半透明衬底、状态圆点胶囊、去皮/计时主次按钮与左对齐设备导航行；调整 `ScaleFragment.kt`、`ScaleActivity.kt`、`ScaleTrendPanel.kt`、`ScaleTrendView.kt` 为左栏双卡（称重主仪表卡 + 10 秒趋势卡）与右栏双卡（App 本地计时 + 设备）对齐网格。
  2. 冲煮笔记页：在 `BrewReviewActivity.kt` 与 `TaskReviewSections.kt` 为顶栏、双栏卡片与底栏统一接管背景绘制与壁纸监听，修复 `fitEditors` 漏算卡片内边距导致的底部截断，优化输入框凹槽与引导占位提示，等高对齐底栏「取消 / 保存笔记」。
  3. 文案与词库：精简 `scale_timer_help`，重命名「个人复盘 → 冲煮笔记」「实际投粉（g，可选）→ 投粉量」「研磨设置 → 研磨度」「查看记录与采样 → 查看萃取详情」「机器计时 → 萃取时长」「结束时秤读数 → 结束秤重」「已观察结束 → 已结束」等文案，同步 `localization/catalog/source.json`、`en.json` 及 `values-en/` 资源。
- 推送与合并：检查工作树 → rebase `origin/develop` → 提交并推送 `feature/scale-screen-redesign` → 通过 `./scripts/create-pr` 运行完整本地检查并创建 PR → 等待 `branch-policy` 与 `verify` 通过后合并。
- 验证证据：
  - 本地脚本：`python3 scripts/test_scale_architecture.py`、`python3 scripts/git_policy.py branch`、`python3 -m unittest discover -s localization/tests`、`python3 localization/validate_catalog.py`、`python3 localization/android_resources.py --check`。
  - 本地 Gradle：`./gradlew :mobile:testMockUnitTest :mobile:testDebugUnitTest :mobile:lintMock :mobile:lintDebug` 与 `./scripts/create-pr` 自动执行的 `scripts/verify-pr-checks full`。
  - 实机视觉验证：小米平板 `M2105K81AC` 覆盖安装同签名 Mock（`170`）与 Debug（`252`），已实拍验证 Mock 包 Studio 浅色与深色两套模式下的电子秤页与冲煮笔记页。自定义照片壁纸实拍未在 Mock 包中执行（Mock 本机未导入照片，已同步更新 Debug 包供用户直接查看）。
- 协议与设备风险：无。仅涉及移动端 UI 布局、视觉样式与文案资源，不修改 BLE 协议编解码、单位、命令队列、状态门禁、持久化记录、重试或停止逻辑。
- 发布：不发版。本地仅按平板既有 `versionCode` 覆盖安装 Debug/Mock 验证。
- 回退：直接 `git revert` 本次合并提交即可恢复旧布局与文案，不影响已保存的萃取历史、冲煮笔记、豆子库存或未知设备操作记录。
- 未完成与阻塞：无。
