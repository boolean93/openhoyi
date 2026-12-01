# 优化曲线列表行展示并移除“找到 N 条曲线”文案

- **需求与范围：** 用户反馈曲线列表页内容空洞（每行副标题重复显示 `压力 bar / 流量 mL/s`），且“找到 100 条曲线”文案没有必要；后续平板截图复核中确认列表副标题不需要“本地草稿”前缀。本轮移除曲线列表顶部的计数文案（空筛选仍由列表空状态承接），并将列表行副标题统一改为展示每条曲线的实际配方参数与使用次数（温度 · 水量上限，有使用记录时附带 `使用 N 次`，未确认单位曲线保留 `目标单位未确认`；无摘要内容时隐藏副标题退回单行）。
- **来源分支/基线提交：** `origin/develop`（`9f252d16`）。
- **工作分支：** `fix/curve-list-summary`，PR 目标为 `develop`，遵循 [Git 工作流](../git-workflow.md)。
- **改动文件与步骤：**
  1. 新增 `CurveListRowSummary.kt`，统一格式化列表行副标题（纯展示逻辑，不改动启动资格或参数编码）。
  2. 修改 `CurveFragment.kt` 与 `CurveActivity.kt`：移除 `resultCount` 计数视图及 IME/刷新分支；刷新列表时缓存每条曲线使用次数，并在列表行绑定 `CurveListRowSummary`。
  3. 新增 `CurveListRowSummaryTest.kt` 单元测试，更新引用旧 `product/curve-library/count` 的 3 处 UI 检测断言。
- **推送与合并：** 本地运行 `./scripts/verify-pr-checks full` 及单测构建检查通过后，通过 `./scripts/create-pr` 推送工作分支并创建 PR，等待 `branch-policy`、`verify` 必需检查通过后由用户确认合并。
- **协议与设备风险：** 无影响。仅调整曲线库列表页只读展示与计数文案，不修改 BLE 协议、曲线参数编码、启动资格判断、历史/使用记录存储或机器控制。
- **发布：** 不发版，不改签名、包名与版本号，未经明确授权不覆盖安装平板真实包。
- **回退：** 直接 revert 本次提交即可恢复原列表副标题与计数文案，不涉及数据结构或持久化变更，无需卸载或清数据。
- **未完成与阻塞：** 实机平板安装与最终肉眼验收待用户确认；当前会话模型切换限制下仅由当前助手完成实现与本地验证，不宣称独立 Astra 复核。

## 验证记录

- `./gradlew --no-daemon --console=plain -Dorg.gradle.jvmargs="-Xmx3g" :mobile:testDebugUnitTest --tests "io.openhoyi.mobile.CurveListRowSummaryTest" :mobile:testMockUnitTest --tests "io.openhoyi.mobile.CurveListRowSummaryTest"` — 通过（5 项单测在 Debug 与 Mock 均通过）。
- `./scripts/verify-pr-checks full` 与 `:mobile:assembleMockAndroidTest` — 全部通过。
- 平板 Mock 实拍验收（小米平板 `elish`，`io.openhoyi.mobile.mock`，`versionCode=170`，`0.2.0-local.170-curve-list-summary`，APK SHA-256 `01d505e1412b139f8b901817a19a9642d41c52c94a64582f12be56869577a22c`）：确认无“找到 100 条曲线”文案，工厂与自定义曲线均整齐单行展示温度、水量上限及正数使用次数，无“本地草稿”前缀与多余换行。真实包 `io.openhoyi.mobile`（`0.2.0-dev.204`，前台连接服务运行中）未改动。
