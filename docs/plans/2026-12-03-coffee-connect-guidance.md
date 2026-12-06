# 新用户咖啡机连接引导与排障体验优化

- 需求与范围：针对新用户首次打开 OpenHOYI 不知如何连接咖啡机、首次按钮误写为「重试」且在设置页空点无响应、5 秒扫描偏短且扫不到缺少排查提示、6 位连接密码缺少默认值与认证中断纠错闭环等痛点，补齐首页未连接轻引导条、3 步轻量连接向导、设置页原地自动扫描与排障卡、默认密码 `123456` 说明及认证失败重输密码闭环。
- 来源分支/基线提交：`develop`（基线 `585eae99`）。
- 工作分支：`feature/coffee-connect-guidance`。
- PR 目标：`develop`。
- 改动文件与步骤：
  1. 新增纯策略层 `CoffeeConnectionGuidance.kt` 及单测 `CoffeeConnectionGuidanceTest.kt`，统一管理首次连接/重试/重输密码按钮语义、系统权限/定位/蓝牙前置检查、首页轻引导条显示条件与 3 步向导状态推导。
  2. 新增 `HomeConnectBanner.kt`、`CoffeeConnectionWizardDialog.kt`、`CoffeeTroubleshootCard.kt`、`CoffeeConnectionHelpDialog.kt` 及中英文资源 `coffee_connect_guide.xml`，接入 `MainActivity.kt`、`HomeFragment.kt`、`TaskShellStatusView.kt`。
  3. 升级 `SettingsDeviceControls.kt`、`AppSettingsFragment.kt`、`ExtractionFragment.kt`、`MobileService.kt`（手动扫描延长至 10 秒，消除未绑定咖啡机时点「重试」无响应及取消蓝牙误报缺权限的问题，补充认证失败原地重输密码与 3 条排障提示）。
  4. 扩展 `MockDeviceRuntime.kt` 与 `MobileService.kt` 的 Mock 分支以支持未连接、认证中断及 `123456` 成功配对的实机 UI 演示（默认启动仍保持 `READY`，不改变既有单测行为）。
- 推送与合并：检查工作树 → 本地验证 → 普通推送 `feature/coffee-connect-guidance` → 通过 `./scripts/create-pr` 创建 PR → 等待 `branch-policy`、`verify` 两项 PR 必需检查通过 → 合并到 `develop`。
- 验证证据：
  - `python3 localization/validate_catalog.py`、`python3 localization/android_resources.py --check`、`./gradlew :mobile:testDebugUnitTest :mobile:testMockUnitTest :mobile:lintDebug` 与 `./scripts/create-pr` 全量本地 verify。
  - 小米平板 `M2105K81AC` 覆盖安装同源码 Mock（170）与 Debug（210）双包，实拍深色与浅色主题下全新首进首页引导条、3 步连接向导、默认密码 `123456` 说明、错密码认证中断纠错、设置页自动扫描与排障卡及常见问题弹窗。
- 协议与设备风险：不修改任何蓝牙帧编码、单位、GATT 队列、机器控制门禁、未确认恢复记录持久化、自动重发或停止判定；仅优化 UI 引导、手动扫描时长（5s → 10s）及权限/密码/排障交互，不绕过或自动提交真实设备密码，不记录明文密码。
- 发布：不发版。本地平板验收沿用已装 versionCode（Mock 170 / Debug 210）与原签名覆盖安装，保留两端数据。
- 回退：通过常规 `git revert` 回退本 PR 即可；不涉及存储格式破坏性变更，回退不会清除任何已保存设备凭据或未知设备操作记录。
- 未完成与阻塞：真实咖啡机硬件 BLE 10 秒扫描、硬件密码 `AUTH` 中断实机交互及 Android 11 以下系统定位开关跳转需在对应真机环境验收，Mock 演练不代替硬件验收。

具体规则以 [Git工作流](../git-workflow.md) 为准。
