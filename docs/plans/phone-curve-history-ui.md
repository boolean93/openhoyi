# 手机曲线横屏与历史详情适配

- 基于 `develop` 的 `26438857`，工作分支 `fix/phone-curve-history-ui`，PR 目标 `develop`。流程见 [Git 工作流](../git-workflow.md) 与 [任务规划模板](task-template.md)。
- 复现（手机用户实拍）：
  1. 曲线详情页在手机横屏时触发 `shortPreview` 纯文本回退，阶段计划（`CurveRecipePlanView`）被隐藏，无法直接看到阶段。
  2. 历史详情页在手机横屏时，「返回记录列表」单独占顶上一整行，挤占垂直空间。
  3. 历史详情页的 4 个操作按钮（AI 评价、对比两杯、编辑、打印）与图标（含「查看详情」）在手机上视觉过大；竖屏放不下一行时退化为 4 条通栏纵向堆叠，占据大半屏幕。
- 约束与方案（以 `smallestScreenWidthDp < 600` 区分手机与平板，平板零改动）：
  1. **曲线详情手机横屏**：采用顶部固定工具栏 + 中间 `detailScroll` 连续滚动（元数据 + 指标 + `CurveRecipePlanView` 阶段计划）+ 底部紧凑 48dp 操作栏，不再因矮屏退回纯文本而隐藏阶段；同时修正序列曲线在 `updatePreviewSpace` 中的阶段可见判断。
  2. **历史详情手机横屏返回按钮**：单栏手机横屏与竖屏统一把返回按钮收入标题行左侧 `48×48dp` 紧凑 `←` 图标按钮（保留 `history_back_to_list` 无障碍描述），并收紧手机横屏历史页外层上下留白。
  3. **历史详情手机操作按钮与图标**：仅在手机端将操作按钮视觉胶囊通过上下 5dp `InsetDrawable` 收紧为 38dp 视觉高（保留 48dp 完整触控目标与照片模式半透明衬底），图标缩小至 16dp（文字使用 SP 随应用字号缩放）；`HistoryShotActionGroup` 在手机端优先单行紧凑并排，放不下时转为 2 列等宽网格，仅在极端超长文本下回退纵向，彻底避免 4 条通栏堆叠。
- 验证：
  - JVM 单测（`TaskLayoutPolicyTest`、`HistoryActionsBudgetTest`、`AppFontSizeCoverageTest`）与仓库本地 PR 检查。
  - 编译标准 Mock APK，分别核对平板原分辨率零退化及手机横竖屏实际界面效果（注明设备、分辨率、主题与背景模式）。
- 风险与回退：仅调整手机尺寸（`smallestScreenWidthDp < 600`）的页面布局与按钮视觉样式，不修改 BLE 协议、萃取/停止控制、数据存储或签名；如需回退，revert 本次 PR 即可。
