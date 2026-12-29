# OpenHOYI 腾讯云用户体验监控（RUM / TDEM）接入与本地 AI 分析指南

本文档记录 OpenHOYI Android 端接入腾讯云用户体验监控（RUM / 底层 Android SDK `com.tencent.tdem:tdem:0.1.24`）的线上配置、环境隔离策略、首期 15 个核心事件 Schema，以及本地拉数喂给 AI 分析的操作方式。

---

## 一、线上应用参数

- **控制台产品**：腾讯云可观测平台 → 用户体验监控（地域：`ap-guangzhou`）
- **业务系统 ID (`GID`)**：`rum-FMtRSvz8pUGJ`（名称：`OpenHOYI`）
- **应用 ID (`AppID`)**：`app-JCN5YQkPLKQN`（名称：`OpenHOYI`，平台：`Android`）
- **上报 ID (`project_key`)**：`efcNGgRhLVyv`
- **上报域名 (`url`)**：`https://dem.rumt-zh.com`
- **官方接入文档**：<https://cloud.tencent.com/document/product/248/138885>

---

## 二、客户端接入与环境隔离策略

1. **纯 SDK 零侵入接入**：
   - 使用 Maven 仓库 `https://maven.cnb.cool/tencent-dem/release/-/packages/`（限定 `includeGroup("com.tencent.tdem")`）引入 `com.tencent.tdem:tdem:0.1.24`。
   - 不引入 ASM 字节码插桩插件 `tdem-plugin`，并显式关闭 `Behavior` / `Http` / `Lag` / `Launch` / `Struggle` / `Replay` 六个侵入式插件；仅保留核心会话、`Device`、`Crash`、`ANR` 及自定义 `TDEM.getInstance()?.track(name, tags, properties)` 上报，确保对 BLE 通信、AI/LAN 网络与 UI 渲染零副作用。
2. **Release / Debug / Mock 隔离**：
   - **Release（正式版 & Develop Prerelease，`!BuildConfig.DEBUG && !BuildConfig.MOCK_MODE`）**：默认自动初始化并上报（`build_channel = "release"`, TDEM `env = "production"`）。
   - **Debug & Mock 默认构建（`forceEnableInDebug == false`）**：默认 **100% 关闭**（`NoOpAnalyticsSink`），确保日常开发、CI Mock 门禁与模拟演示绝不污染真实用户 DAU/MAU。
   - **显式联调开关 `-PenableRumInDebug=true`（`BuildConfig.RUM_FORCE_ENABLE_DEBUG = true`）**：允许 Debug 与标准 Mock 包（`io.openhoyi.mobile.mock`）开启联调上报，以便在平板上安全装机验收而不影响真实 DEV 包数据：
     - Mock 包：`build_channel = "mock_forced"`，TDEM `env = "development"`
     - Debug 包：`build_channel = "debug_forced"`，TDEM `env = "development"`
   - 可选 Gradle 覆盖属性：`-PrumProjectKey=...`、`-PrumServerUrl=...`。
3. **持久化匿名设备 ID**：
   - 首次启动生成 `oh_<32位随机十六进制>`，独立保存于 `openhoyi_analytics` SharedPreferences（不纳入应用备份 `AppBackupSpec`，避免跨机恢复覆盖设备 ID），同时传入 TDEM 的 `deviceId` 和 `userId` 实现精准 DAU/MAU 去重。
4. **三条红线**：
   - 萃取时长 `< 12 秒` 的非中断冲洗统一在 `brew_finished.outcome` 标为 `purge_flush`，不污染有效成杯统计。
   - 零敏感原文上报：内置字段黑名单与正则过滤，严禁上报 DeepSeek API Key、豆名/烘豆商/风味笔记原文、AI 聊天内容、局域网 IP/端口或分享链接/二维码原文。
   - 不埋页面浏览/Tab 切换流水，绝不在高频温度/压力/重量回调中发埋点。

---

## 三、1 分钟配置腾讯云 CAM 只读密钥并本地拉数给 AI

### 1. 创建最小权限只读子账号

1. 登录腾讯云控制台 → **访问管理（CAM）** → **用户** → **用户列表** → **新建用户** → **自定义创建**。
2. 访问方式仅勾选 **编程访问**（无需控制台密码），用户名例如 `openhoyi-rum-readonly`。
3. 权限策略搜索并仅勾选 **`QcloudRUMReadOnlyAccess`**（只读，不可改配置、不可删数据）。
4. 创建完成后复制生成的 `SecretId` 和 `SecretKey`（切勿写入 Git 仓库）。

### 2. 配置本地只读密钥并一键增量拉取 + 生成摘要

推荐将只读密钥保存在仓库外的 `~/.config/openhoyi/rum-readonly.env`（`chmod 600`，严禁写入 Git 仓库）：

```bash
mkdir -p ~/.config/openhoyi
cat > ~/.config/openhoyi/rum-readonly.env <<'EOF'
export TENCENTCLOUD_SECRET_ID="你的只读SecretId"
export TENCENTCLOUD_SECRET_KEY="你的只读SecretKey"
EOF
chmod 600 ~/.config/openhoyi/rum-readonly.env
```

脚本走腾讯云 **TDEM（RUM 2.0）OpenAPI**（`DescribeTDEMEventSearch` + `DescribeTDEMEventSearchSummary`，Endpoint `rum.tencentcloudapi.com`，Version `2021-06-22`，默认 Region `ap-guangzhou`，默认 AppId `app-JCN5YQkPLKQN`）。运行时优先读取当前环境变量中的 `TENCENTCLOUD_SECRET_ID` / `TENCENTCLOUD_SECRET_KEY`；若环境变量未设置，会自动读取 `~/.config/openhoyi/rum-readonly.env`（也可通过 `--env-file` 指定路径）。

```bash
# 增量拉取近 7 天原始埋点到 local_analytics/rum_events.jsonl（按 EventId 去重并按 Timestamp 排序），同时拉取 crash/anr/no_response 稳定性概览并输出 Markdown 摘要
python3 scripts/rum_pull_for_ai.py --days 7 --summary
```

常用参数：

```bash
# 从上次拉取的最后一条事件继续增量拉取（带 5 分钟重叠窗口，自动按 EventId 去重）
python3 scripts/rum_pull_for_ai.py --since-last --summary

# 指定自定义时间范围、AppId、事件分类与分页大小（默认 --app-id app-JCN5YQkPLKQN --category custom --page-size 100）
python3 scripts/rum_pull_for_ai.py --app-id app-JCN5YQkPLKQN --start 2026-12-28T00:00:00+08:00 --end 2026-12-30T00:00:00+08:00 --category custom --page-size 100 --summary

# 显式指定密钥文件（环境变量仍然优先于文件）
python3 scripts/rum_pull_for_ai.py --env-file ~/.config/openhoyi/rum-readonly.env --days 30 --summary

# 纯离线模式：无需网络和密钥，直接基于本地 JSONL 生成摘要或保存给本地 AI 分析（默认自动排除 debug_forced/mock_forced/development 联调数据，按北京时间 UTC+8 核算 DAU）
python3 scripts/rum_pull_for_ai.py --input local_analytics/rum_events.jsonl --summary --summary-out local_analytics/summary.md

# 联调验收模式：纳入 debug_forced / mock_forced / development 测试事件进行核对
python3 scripts/rum_pull_for_ai.py --input local_analytics/rum_events.jsonl --summary --include-dev
```

> 提示：`local_analytics/` 已加入 `.gitignore`，拉回来的原始 JSONL 和摘要不会误提交进仓库。本地 AI 可直接读取 `local_analytics/rum_events.jsonl` 做任意交叉统计（如“平板用户 vs 手机用户挂秤率对比”“固件版本 vs 蓝牙无响应恢复率”等）。

---

## 四、事件与字段字典（供本地 AI 分析参考）

### 全局公共属性（位于每条事件的 `tags`）

| 字段 | 类型 | 说明 / 枚举值 |
| --- | --- | --- |
| `device_id` | string | 匿名设备标识（`oh_<hex>`），用于 DAU / MAU 去重 |
| `app_version` | string | 应用版本名（`BuildConfig.VERSION_NAME`） |
| `build_channel` | string | `release` / `debug_forced` / `mock_forced` |
| `form_factor` | string | `tablet`（`sw >= 600dp`）/ `phone_portrait` / `phone_landscape` |
| `ui_style` | string | `studio` / `classic` |
| `theme_mode` | string | `light` / `dark` |

### 首期 15 个核心事件（位于每条事件的 `properties`）

#### 0. 应用活跃兜底（1 个）

| 事件名 | 触发时机 | 属性字段与取值说明 |
| --- | --- | --- |
| `app_open` | 进程首次进入前台触发 1 次 `cold`；切后台停留 `>= 30 分钟` 后切回前台触发 1 次 `warm`（短时切后台 `< 30 分钟` 与界面重建不重复触发；用于兜底纯浏览打开用户的 DAU / MAU） | `launch_type`（`cold` / `warm`） |

#### 1. 外设生态与稳定性（4 个）

| 事件名 | 触发时机 | 属性字段与取值说明 |
| --- | --- | --- |
| `machine_connected` | 咖啡机 BLE 会话进入 `READY`（按连接代次去重） | `firmware_version`（字符串，如 `1.1.3` / `unknown`）；`is_first_pair`（boolean） |
| `machine_unresponsive` | 咖啡机蓝牙单向无响应自救链路关键节点 | `firmware_version`；`action`（`shown` / `retry_clicked` / `recovered`）；`machine_phase`（`idle` / `preheating` / `brewing`） |
| `scale_connected` | 蓝牙电子秤进入 `READY`（按连接 ticket 去重） | `brand_family`（`bookoo` / `felicita` / `difluid` / `timemore` / `acaia` / `other`）；`model`（规范型号标识）；`capability_tier`（`stop_by_weight` / `stop_by_water` / `read_only`）；`is_auto_reconnect`（boolean） |
| `printer_used` | 热敏小票机蓝牙打印或标签机（如 Supvan T50 Pro）出纸结算 | `printer_type`（`thermal` / `label`）；`paper_or_model`（如 `58mm` / `80mm` / `t50_pro`）；`result`（`success` / `failure`） |

#### 2. 核心冲煮闭环与启停（4 个）

| 事件名 | 触发时机 | 属性字段与取值说明 |
| --- | --- | --- |
| `preheat_action` | 预热下发、到达目标温度、用户取消预热或下发休眠 | `action`（`start` / `cancel` / `reached_target` / `sleep`）；`entry`（`home` / `nav_card` / `extraction_dock` / `extraction_dialog` / `extraction` / `auto_leave`）；`target_temp_c`（int，可选） |
| `brew_started` | 萃取真正开始（App 启动或物理拨杆识别确认，单杯去重） | `trigger_source`（`screen_button` / `home_quick_slot` / `continue_cup` / `extraction_dock` / `right_lever` / `left_lever`）；`ui_mode`（`studio` / `classic`）；`recipe_type`（`factory` / `custom_single` / `pour_over` / `custom_sequence` / `quick_slot` / `manual_lever` / `right_lever_auto` / `captured`）；`has_bean`（boolean）；`has_scale`（boolean）；`stop_strategy`（`by_weight` / `by_water` / `manual`） |
| `brew_finished` | 仅对已触发 `brew_started` 的活跃萃取上报一次（按 `shotId` 消费后立刻清空会话上下文，未触发 `brew_started` 的短时被动放水/状态刷新不再产生 0 秒幽灵上报，也不复用上一杯残留字段） | `outcome`（`valid_cup` / `purge_flush`［时长 `< 12s`］/ `manual_early_stop` / `aborted`）；`actual_stop_reason`（`auto_weight` / `auto_water` / `manual_or_lever` / `disconnect_fallback` / `other`）；`duration_sec`（number，保留 1 位小数）；`reached_target_weight`（boolean）；`step_count`（int，曲线段数/手冲分段数） |
| `brew_note_saved` | 用户保存单杯冲煮复盘/笔记且内容有变化 | `entry`（`finish_dialog` / `history` / `ai_chat`）；`has_rating`（boolean）；`has_next_tip`（boolean）；`has_bean`（boolean） |

#### 3. 豆库、AI 与高价值功能渗透（6 个）

| 事件名 | 触发时机 | 属性字段与取值说明 |
| --- | --- | --- |
| `bean_action` | 豆库建豆/入库、快捷备豆或归档空豆批次 | `action`（`create` / `quick_prep` / `archive_empty`）；`source`（`manual` / `ai_bag_scan` / `doucang_sync`） |
| `recipe_imported` | 配方导入（扫码/链接/预览落库）或编辑器新建/复制模板；支持从带中文说明、标点、Markdown 链接或代码围栏的分享文案中提取链接/JSON；空白输入与对同一未改动非法文本的重复点击不重复上报 `failure` | `source`（`qr_scan` / `paste_link` / `create_custom` / `create_pour_over` / `clone_template`）；`recipe_kind`（`espresso` / `pour_over`）；`result`（`success` / `failure`） |
| `share_exported` | 分享/保存单杯卡、配方码卡片或系统 PDF 打印 | `content_type`（`single_cup` / `recipe_code` / `pdf`）；`card_theme`（`porcelain` / `obsidian` / `thermal` / `none`）；`with_qr_code`（boolean） |
| `ai_used` | HOYI.AI 对话、自动/手动杯评、快捷模板、豆袋识别、配方编辑或文档 OCR 完成/失败 | `scene`（`free_chat` / `cup_review` / `quick_chip` / `bag_ocr` / `recipe_edit` / `doc_ocr`）；`result`（`success` / `failure`） |
| `doucang_sync` | 豆仓 App 局域网联动开启服务、配对结果、增量同步完成 | `action`（`enable_service` / `first_pair` / `incremental_sync`）；`result`（`success` / `failure`） |
| `backup_action` | 全量数据备份导出（手动/自动）或恢复完成/失败 | `action`（`export` / `restore`）；`result`（`success` / `failure`） |
