# 曲线与萃取记录分享工作台重构

- 需求与范围：基于第一性原理重构曲线分享与萃取记录分享体验。将两处分享统一为「所见即所得」双栏/竖屏自适应工作台（左侧实时预览最终成品卡片、右侧精简风格/开关/主次动作与折叠专业输出）：
  1. 曲线分享（`CurveShareActivity` + `CurveShareCardRenderer` + `CurveShareCodec`）：新增浅瓷/暗夜双套 1080px 配方卡片（覆盖单曲线与手冲/多曲线编排）、可开关导入二维码、临时冲煮备注、可读配方口令+链接复制与整段消息自动提取解析、直写相册 `Pictures/OpenHOYI`、一步分享 JSON 文件（通过 `CurveShareFileProvider` 缓存隔离，不污染相册）。
  2. 萃取记录分享（新增 `ShotShareActivity` + `ShotShareCardRenderer`，历史详情操作栏一级入口升级为「分享」）：独立出 1080px 全彩实测曲线卡片（浅瓷/暗夜），按需开关 4 条曲线、品鉴复盘、门店署名与「附带同款配方二维码」联动，支持一键复制萃取笔记、导出单杯采样 CSV，并保留 80mm/58mm 热敏小票预览与蓝牙打印工作台通道。
- 来源分支/基线提交：`develop` + `83731578`
- 工作分支：`feature/share-workbench-redesign`
- PR目标：`develop`
- 改动文件与步骤：
  - 新增 `ShareWorkbenchCommon.kt`：共享浅瓷/暗夜色板、品牌与 QR 底部画笔、`ShareMediaHelper`（缓存隔离分享 + MediaStore 相册直存）、`ShareCardPreviewView` 与共享控件。
  - 新增 `mobile/src/main/res/values/share_workbench.xml` 与 `values-en/share_workbench.xml` 中英文资源。
  - 升级 `CurveShareCodec.kt`：支持从整段带摘要的分享文本中自动正则提取曲线分享链接，提供可读口令格式化工具。
  - 重构 `CurveShareCardRenderer.kt` 与 `CurveShareActivity.kt`：实现浅瓷/暗夜双风格卡片渲染与所见即所得工作台。
  - 新增 `ShotShareCardRenderer.kt` 与 `ShotShareActivity.kt`：实现全彩实测曲线卡片、同款配方 QR 联动、萃取笔记复制、单杯 CSV 导出与热敏打印通道衔接。
  - 更新 `HistoryDetailContent.kt`、`AndroidManifest.xml`、`TaskNavigationModel.kt` 及单测 `CurveShareCodecTest.kt`、`ShotPrintReceiptTest.kt`、`TaskNavigationModelTest.kt`。
- 推送与合并：检查工作树 → 运行 `./scripts/create-pr --check-only` 本地完整检查 → 普通推送 `feature/share-workbench-redesign` → 通过 `./scripts/create-pr` 创建指向 `develop` 的 PR → 等待 `branch-policy`、`verify` 两项必需检查通过后合入 `develop`。
- 验证证据：本地运行 `./scripts/create-pr --check-only`（含完整 JVM 单测、构建、lint、策略与本地化校验）；小米平板 `M2105K81AC` 安装标准 Mock 包（`io.openhoyi.mobile.mock`，`versionCode=170`）完成萃取浅瓷/暗夜/热敏与曲线单曲线/多曲线手冲实机截图及相册直写验证。
- 协议与设备风险：无蓝牙协议、机器写入帧、队列门禁、停水或未知记录恢复逻辑改动。所有曲线导入继续经过 `CustomCurveDocument.validate()` 与人工确认预览；热敏蓝牙打印继续沿用原有 `ShotPrintActivity` 通道。
- 发布：不发版，不修改正式版本号、签名或发布标签。
- 回退：通过常规 revert PR 回退；不改变历史记录、冲煮日志或曲线持久化数据结构，无需卸载或清数据。
- 未完成与阻塞：手机竖屏、深色系统主题及物理热敏机实体出纸未在本轮平板 Mock 实测覆盖，留作后续验收；不影响本次 PR 合入 `develop`。

具体规则以 [Git工作流](../git-workflow.md) 为准。
