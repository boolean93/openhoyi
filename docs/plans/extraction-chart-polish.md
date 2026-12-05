# 萃取曲线页观感与交互体验优化

- 需求与范围：优化实时萃取曲线页的视觉层次与多尺寸交互细节，包括 5 曲线统一实线与柔和渐变填充、浅/深色配色与更通透的浅色绘图底色、多轴留白与右侧累积轴稀疏刻度、去轴顶横杠与空画布“尚无数据”提示、图例圆点与圆角聚焦胶囊、顶栏「曲线 5/5」与「工具」胶囊及三滑块图标、秤读数精简去重与玫瑰色圆点联动、圆角一体化卡片与四态启动/预热/降温按钮（双行等宽数字与底部胶囊进度条）、手机窄屏/竖屏/横屏适配，以及萃取中导航栏保持全彩清晰并在点击切页时弹出拦截提示。不动底部预设 Dock 栏。
- 来源分支/基线提交：`develop` + `000963d94c85fcee6d2b332cbd550bfe64290719`（远端 `origin/develop` 当前 `a5b7a8d6a2682f1e3ae17483a0c36fdb6c4aeb1a`，无文件冲突）。
- 工作分支：`feature/extraction-chart-polish`。
- PR目标：`develop`。
- 改动文件与步骤：
  - `mobile/src/main/kotlin/io/openhoyi/mobile/ExtractionHistoryVisualStyle.kt`：统一 5 曲线实线、渐变填充、浅/深色配色、窄屏自适应轴留白、去轴顶横杠、去实时空画布“尚无数据”文字、阶段 `#1-#5` 标签胶囊及零附近流速毛刺显示抑制。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/ExtractionOverlayView.kt`：图例改用实心圆点与圆角聚焦胶囊、移除相邻分隔线、为竖屏独立 2×2 图例补充圆角卡片衬底。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/ExtractionScaleReadoutView.kt` 及 `values`/`values-en` `extraction_scale_readout.xml`：秤读数与出液重玫瑰色点联动、结束态去重文案、竖屏隐藏左侧多余竖线并占满可用宽度。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/ChartSeriesSelector.kt`、`ExtractionToolsDrawable.kt`、`ExtractionFragment.kt`：统一顶栏「曲线 5/5」与「工具」胶囊按钮与三滑块图标、修正窄屏 48dp 纯图标居中与 `pageHeader` 内边距、合并图表与底部操作区为圆角卡片、实现四态启动按钮配色与降温优先判断。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/AutoPreheatButton.kt`：预热/降温按钮改为居中双行层级（`tnum` 等宽数字，解决三位目标温度换行）与 `drawRoundRect` 底部胶囊进度条。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/LiveEndpointLabelLayer.kt`：实时端点读数改用圆角半透明数值胶囊与描边端点圆点。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/TaskNavigationView.kt` 及 `values`/`values-en` `extraction_navigation_lock.xml`：萃取中保留导航安全锁与无障碍锁定描述，移除 `alpha = 0.38f` 置灰，点击切换时拦截并弹单实例 Toast 提示。
- 推送与合并：检查工作树 → `./scripts/create-pr` 本地完整验证 → 普通推送工作分支 → 创建指向 `develop` 的 PR → `branch-policy`、`verify` 两项 PR 必需检查通过 → 合并至 `develop` 并跟进 Develop 自动测试版预发布（`branch-policy`、`verify`、`lifecycle`、`upgrade` 四项通过后的 `dev-*` prerelease）。
- 验证证据：
  - 单元测试与 Mock 构建：`./gradlew :mobile:testMockUnitTest :mobile:assembleMock -PhoyiVersionCode=170 -PhoyiVersionName=0.2.0-local.170` 通过（APK SHA256 `1da73fa66441e84682074db8cb1ac21f115942d1e6da611feec93b8d7bb2432b`）。
  - 平板实机 Mock 覆盖安装（`192.168.31.201:5555`，`io.openhoyi.mobile.mock`，`versionCode=170`）实拍验证：浅/深色壁纸、待机/运行/结束/多段手冲/休眠保护、预热态（`autoPreheatChecks`、`shortcutDirectStartChecks -e shortcutTheme light`）、窄屏/竖屏/横屏手机尺寸（`chartSeriesSelectorChecks` + `FixedChartAxesChecks` + 小窗实拍）、萃取中全彩导航栏及点击拦截 Toast。
  - PR 创建前由 `./scripts/create-pr` 执行完整本地 `scripts/verify-pr-checks full` 并写入 PR 正文；合并后等待 GitHub Actions 必需检查与 `develop` 自动预发布。
- 协议与设备风险：纯 UI 呈现、交互样式与文案优化，不修改蓝牙协议编码、单位、发送队列、安全门禁、未知记录存储、重试或停止逻辑；萃取中导航锁定仍由 `MainActivity.select()` 与 `ExtractionNavigationLock` 强制拦截，不改变硬件行为。
- 发布：不发稳定版/RC；合入 `develop` 后跟进已持续授权的 Develop 自动测试版预发布通道（`dev-<versionCode>` prerelease）。
- 回退：通过常规 revert PR 回退上述 UI 文件即可，不涉及数据 schema 变更，保留既有历史记录与未确认状态记录。
- 未完成与阻塞：无阻塞；待完成本地 PR 检查、GitHub 必需 CI、合并至 `develop` 并确认 Develop 自动测试版发布。

具体规则以 [Git工作流](../git-workflow.md) 为准。
