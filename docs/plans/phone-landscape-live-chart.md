# 手机横屏实时萃取曲线紧凑布局

- 需求与范围：用户反馈手机横屏萃取时实时曲线被压得很扁。原因是实时萃取页仅针对矮竖屏（`compactPortrait`）做了布局收紧，未覆盖手机横屏（可用高约 310–360dp），导致底部 `actionDock` 因四/五指标条折行占去 108–160dp、顶部 `pageHeader` 占去 56–120dp（含窄宽退化竖排 4 行）、图表轴边距再占 96dp，真实绘图区仅剩约 0–52dp。本次仅在矮横屏（`!portrait && screenHeightDp <= 500`）启用紧凑布局：底部收起重复多行指标条与空闲按钮占位保持单行 48–52dp、顶栏保持单行不竖排堆叠（最低 40dp，窄宽自动缩为图标按钮）、图表使用 12sp 轴标签与收紧的上下边距；平板横屏与竖屏保持不变。
- 来源分支/基线提交：`develop`（`6aaf3461`）
- 工作分支：`fix/phone-landscape-live-chart`
- PR目标：`develop`
- 改动文件与步骤：
  - `mobile/src/main/kotlin/io/openhoyi/mobile/TaskLayoutPolicy.kt`：新增 `compactLandscapeExtraction(availableHeightDp, portrait)` 判定。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/ExtractionHistoryVisualStyle.kt`：为 `ProductHistoryChartRenderer` 增加可选 `compactLiveAxes` 模式（默认 false），矮横屏启用 12sp 轴标签并收紧上下留白，避免双行轴标题抢占绘图区。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/ExtractionOverlayView.kt`：透传 `compactLiveAxes`，将 `liveHeaderHeightPx` 下限由 48dp 降至 40dp（默认值仍为 48dp）。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/ExtractionFragment.kt`：接入 `compactLandscape` 顶栏/底栏紧凑布局，并在无按钮显示（如手动萃取）时隐藏空的 `actionButtonsContainer`。
  - `mobile/src/test/kotlin/io/openhoyi/mobile/TaskLayoutPolicyTest.kt`：补充 `compactLandscapeExtraction` 单测。
- 推送与合并：检查工作树 → 本地 `./scripts/create-pr --check-only` 与定向验证 → 推送工作分支 → 通过 `./scripts/create-pr` 创建 PR → 等待 `branch-policy` 与 `verify` 通过后合并。
- 验证证据：待执行本地 verify（含单测、构建、lint）与实测检验后回填。
- 协议与设备风险：纯 UI 布局与显示尺寸调整，不改动任何 BLE 报文编码、单位、发送队列、控制门禁、未知写入恢复记录或停机逻辑；不操作真实咖啡机。
- 发布：不发版。
- 回退：直接回退本 PR 提交即可，无持久化数据结构变化，不影响已有用户数据或未知设备操作记录。
- 未完成与阻塞：未在物理手机实机抓拍，合并后可在设备测试或真机复验。

具体规则以 [Git工作流](../git-workflow.md) 为准。
