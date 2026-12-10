# App 数据备份与恢复规划

- 需求与范围：为原生 Android 应用新增完整的数据备份与恢复能力，避免换机、重装或异常导致用户核心数据丢失。支持（1）手动导出/导入单文件 `.zip` 备份包，恢复前展示摘要并确认全量覆盖；（2）可选的本地目录自动定期备份（SAF 目录授权、每天/每 3 天/每周频率、自动保留最近 5 份）。备份范围覆盖核心冲煮资产（自建曲线、曲线序列、曲线使用记录、快捷槽位绑定、豆仓库存/风味/备豆状态、冲煮记录与采样点、拨杆配方、旧版导入历史与曲线）、应用偏好设置以及当前生效的自定义壁纸；明确排除 AI API Key、咖啡机凭据、加密 AI 对话及附件、蓝牙配对/连接状态、未确认的写入与萃取安全恢复记录、诊断日志和更新包缓存。
- 来源分支/基线提交：`develop`（`origin/develop` @ `feaf89de`）。
- 工作分支：`feature/app-data-backup`（独立工作树 `/Users/boolean93/workspace/hoyi_app/openhoyi-data-backup`）。
- PR目标：`develop`。
- 改动文件与步骤：
  1. 新增纯 JVM 可测的备份核心层（`AppBackupSpec.kt`、`AppBackupArchive.kt`、`AppBackupPreferencesCodec.kt`、`AppBackupEngine.kt`）：定义白名单存储清单、带类型 SharedPreferences JSON 编解码、ZIP 打包与 SHA-256 manifest 校验、Zip Slip/Zip Bomb 防护、摘要统计、暂存与失败回滚的原子恢复逻辑。
  2. 新增 Android 存储桥接与自动备份调度层（`AppBackupStorageAdapter.kt`、`AppBackupPreferences.kt`、`AppBackupTreeStorage.kt`、`AppBackupOwner.kt`）：对接 `filesDir`、`noBackupFilesDir/page-backgrounds`、白名单 `SharedPreferences`、SAF 文档树持久化读写与自动轮转（保留最近 5 份）、以及应用切后台/到期检查和进程干净重启逻辑。
  3. 集成到 `MobileApplication.kt`、`MobileService.kt`（提供恢复前只读安全门禁与停止服务辅助）和 `AppSettingsFragment.kt`（新增 `AppBackupCard.kt` 到「设置 → 维护」顶部）。
  4. 新增中英文文案 `mobile/src/main/res/values/app_backup.xml` 与 `mobile/src/main/res/values-en/app_backup.xml`。
  5. 编写精简但覆盖关键风险的单元测试（`AppBackupArchiveTest.kt`、`AppBackupEngineTest.kt`、`AppBackupScheduleTest.kt`），并执行本地检查（单测、构建、lint、localization 校验）及设备端界面与端到端验证。
- 推送与合并：检查工作树 → 本地验证 → 普通推送 `feature/app-data-backup` → 通过 `./scripts/create-pr` 创建 PR → 等待 `branch-policy` 与 `verify` 通过后合并。
- 验证证据：
  - 本地 JVM 单测、APK 构建、Android Lint 与 localization 校验命令及输出。
  - 标准 Mock 包在设备上的深浅色 + 照片背景界面截图及实际手动导出、校验预览、覆盖恢复重启与自动备份目录验证结果。
- 协议与设备风险：无协议层改动，不修改 `protocol-core`、`device-session` 或 `bluetooth-android`。恢复前增加只读门禁，拒绝在萃取中、预热中或存在未决机器写入/恢复状态时执行恢复；恢复流程严格遵守白名单，绝不读取或清除 `machine_write_safety`、`shot_safety`、`pending_shot.json`、`scale_tare_safety`、`devices`、`coffee_credentials` 等未知/安全记录。
- 发布：本次不发版、不打标签、不修改版本或签名配置。
- 回退：代码可通过 revert PR 完整回退；未改动任何现有数据文件格式，也不依赖新旧格式迁移。用户已导出的 `.zip` 备份包与原有本地数据互不破坏。
- 未完成与阻塞：无。

具体规则以 [Git工作流](../git-workflow.md) 为准。
