# OpenHOYI 开放化架构与 MCP 协议参考（Phase 1 / 2 / 3）

本文档描述 OpenHOYI 内置 **Open MCP Server（Streamable HTTP + SSE）** 的协议规范、能力边界、发现与授权机制及接入方式。

## 1. 架构与隔离

- **独立模块 `open-mcp-core`**：纯 Kotlin / JDK 轻量实现（零额外第三方运行时依赖），不侵入 `beanshelf-sync-sdk`，保证豆仓独立 SDK 保持精简与零回归。
- **独立开关、独立端口、独立 mDNS**：
  - 豆仓同步：Formal `19731` / Mock `19732`，`_openhoyi-sync._tcp.`（HMAC 签名，零改动）。
  - 开放 MCP 服务：Formal `19733` / Mock `19734`，`_openhoyi-mcp._tcp.`（Bearer Token + Scope）。
- **单 Server 多 Client**：同一端口并发服务多个外部客户端（如 Muse、Claude Desktop、Cursor、本地脚本），每客户端拥有独立 Bearer Token、独立 Scope 与独立可吊销状态。
- **安全红线**：
  - 严禁通过网络接口开放加热、启停萃取、紧急停止、修改温度/模式/睡眠计划、杯数清零、修改首页快捷槽位、控制电子秤去皮/打印作业或读取敏感凭据。
  - 设备控制仅严格限定在两项默认关闭、需用户显式单独授权的受控能力：
    1. 蓝牙传输层安全断连（`disconnect_device`，`control:device`，不发送任何机器硬件指令）；
    2. 咖啡机空闲态安全休眠（`sleep_coffee_machine`，`control:power`，直接复用 `MobileService.enterSleepNow()` 与既有 `CoffeeAlarmPolicy` / `DeviceSession.canControlFromIdle()` 门禁，零新增协议 opcode）。

## 2. 发现与双入口授权

1. **入口一：局域网发现 + 6 位 PIN 配对审批（豆仓同款体验）**
   - mDNS 广播 `_openhoyi-mcp._tcp.`（TXT 含 `v`、`sid`、`app`、`bt`、`dn`、`path=/v1/mcp`），设置页同步展示 6 位动态 PIN（60s TTL、连续失败 5 次锁定 5 分钟）与离线配对二维码（`openhoyi://mcp-pair?...`）。
   - 配对端点：
     - `GET /v1/mcp-pair/hello`
     - `POST /v1/mcp-pair/request`（提交 `pin`、`clientId`、`clientDeviceName`、`requestedScopes`）
     - App 端审批（默认仅勾选 `read`，包括 `control:device` / `control:power` 在内的所有扩展 Scope 均默认不勾选，必须由用户显式勾选授予）
     - `GET /v1/mcp-pair/poll?pairSessionId=...`（一次性下发 `bearerToken`、`grantedScopes`、`mcpPath`）
2. **入口二：手动添加客户端（兼容标准 MCP 客户端开箱即用）**
   - 在「设置 → 设备 → 开放 MCP 服务」点「手动添加」，输入名称并勾选 Scope，一次性生成 Bearer Token 与标准 MCP Streamable HTTP JSON 配置：
   ```json
   {
     "mcpServers": {
       "openhoyi": {
         "type": "http",
         "url": "http://<tablet-lan-ip>:19734/v1/mcp",
         "headers": {
           "Authorization": "Bearer <token>"
         }
       }
     }
   }
   ```

## 3. MCP Streamable HTTP + SSE 端点

单端点 `/v1/mcp`（需携带 `Authorization: Bearer <token>`）：

- `POST /v1/mcp`：JSON-RPC 2.0（`initialize`、`ping`、`tools/list`、`tools/call`、`resources/list`、`resources/read`、`resources/subscribe`、`resources/unsubscribe`）。`tools/list` 按当前 Token 的已授 Scope 动态裁剪，且每个工具带 `inputSchema` 与 `annotations`（`readOnlyHint`、`destructiveHint`、`idempotentHint` 等）。调用未授权 Scope 的工具返回 JSON-RPC 错误码 `-32003`（`Forbidden`）。
- `GET /v1/mcp`（`Accept: text/event-stream`）：SSE 长连接流（独立连接池，不占用短请求线程池，每 25s 心跳）：
  - `openhoyi://events`：持久化业务事件流（`shot.completed`、`shot.updated`、`shot.reverted`、`proposal.resolved`、`device.online`、`device.offline`、`alarm.raised`、`alarm.cleared`），带单调序号 `id: <seq>`，重连带 `Last-Event-ID` 自动补推断线漏掉的事件。
  - `openhoyi://telemetry/live`：~1 Hz 节流实时遥测流（需通过 `resources/subscribe` 或查询参数 `?telemetry=1` 订阅；慢客户端自动丢弃旧帧保最新帧），包含去噪连接/休眠语义与结构化机器告警。
- `DELETE /v1/mcp`：主动销毁 `Mcp-Session-Id` 会话与关联 SSE 连接。

## 4. Scope 与全量工具

| Scope | 默认 | 工具 / 资源 |
|---|---|---|
| `read` | 默认勾选 | `get_current_status`、`get_machine_context`、`list_extraction_history`（支持 `sinceMs`/`updatedSinceMs`，含白名单 `stopReason`）、`get_extraction_samples`（含高级曲线持久化 `stageMarkers`）、`get_shot_ai_review`、`list_recent_events`、`list_beans`、`get_bean_detail`、`list_bean_ledger`、`list_curves`（含内置高级模板 `adv-preset-*` 与 `mode=traditional/advanced` 过滤）、`get_curve_document`（支持 Schema 1–4 与 `adv-preset-*` 只读模板）、`list_curve_sequences`、`get_curve_sequence_document`、SSE 资源 `openhoyi://events` 与 `openhoyi://telemetry/live` |
| `propose` | 默认关闭 | `propose_brew_review`、`propose_bean_entry`、`propose_custom_curve`（支持 Schema 1–4 与 `adv-preset-*` 另存，Schema 4 冗余旧字段自动派生）、`propose_curve_sequence`、`get_proposal_status`（入本地「待审外部提案收件箱」，点开进原生编辑页手动点保存生效） |
| `write:notes` | 默认关闭 | `update_brew_review`（走 `BrewJournal.editUserNotes` 刷新 `notesUpdatedAtMs` 兼容豆仓 LWW，并触发 `shot.updated`） |
| `write:beans` | 默认关闭 | `upsert_bean_batch`、`adjust_bean_stock`（幂等防负余额）、`set_prepared_dose`、`set_default_bean`、`delete_bean_batch`（全部走 `BeanInventory` / `BeanMetadataStore` / `BeanPreparation` 领域接口，`defaultCurveId` 支持 `adv-preset-*`） |
| `write:curves` | 默认关闭 | `save_custom_curve`（复用完整安全参数与热切策略校验，支持 Schema 1–4，拦截高级曲线静默降级，仅写 `draft-*`，绝不修改内置模板/槽位或下发机器）、`save_curve_sequence`（仅写 `seq-*`，拒绝嵌套 Schema 4 高级曲线） |
| `control:device` | 默认关闭 | `disconnect_device`（蓝牙传输层安全断连：支持 `coffee` / `scale` / `label_printer` / `receipt_printer`；不发送机器控制命令；旧客户端升级反序列化绝不隐式授予） |
| `control:power` | 默认关闭 | `sleep_coffee_machine`（咖啡机空闲态安全立即休眠：仅在 `READY` + 新鲜清醒 `IDLE` + 无阻断告警且无活跃写入时复用既有休眠命令；旧客户端升级反序列化绝不隐式授予） |

所有提案、直写与设备控制操作（含拦截记录）均记录在本地有界「写入审计日志」（`open_mcp_audit_v1.json`），Bearer Token 仅以 SHA-256 哈希保存且不纳入应用备份导出。

## 5. 设备断连与咖啡机休眠控制规范

### 5.1 权限拆分原则（最小权限隔离）

- **`control:device`（仅传输层断连）**：只操作本机 App 与蓝牙外设之间的 BLE/RFCOMM 会话，**不向咖啡机发送任何硬件写命令**（不断电、不停加热、不改状态）。
- **`control:power`（硬件电源状态控制）**：向咖啡机发送既有 `0x20` 立即休眠指令（使锅炉休眠），与仅断开手机蓝牙连接风险等级不同，因此独立拆分 Scope，默认均不勾选。
- 已有客户端持久记录（`open_mcp_clients_v1.json`）反序列化时严格按已保存列表解析，**绝不会隐式获得** `control:device` 或 `control:power`。

### 5.2 `disconnect_device`（Scope：`control:device`）

- **入参**：`{ "device": "coffee" | "scale" | "label_printer" | "receipt_printer" }`（必填）
- **Annotations**：`readOnlyHint=false, destructiveHint=false, idempotentHint=true`
- **各设备断连语义**：
  - `coffee`（咖啡机 BLE）：复用用户手动断连语义，关闭 GATT 会话并启用 `DeviceUseSession` 5 分钟手动断连暂停（`autoReconnectPaused=true`, `autoReconnectPauseMs=300000`），避免断连后立即被自动重连拉回。
  - `scale`（蓝牙电子秤 BLE）：复用用户手动断连语义，关闭秤会话并启用 5 分钟自动重连暂停。
  - `label_printer`（硕方 T50 Pro 标签机 BLE/RFCOMM）：断开 `LabelPrintManager` 当前按需连接会话；若正在传输/打印中或握手中则拒绝断连，避免打废纸。
  - `receipt_printer`（80/58mm ESC/POS 热敏小票机）：`ShotPrintTransport` 仅在单次打印作业期间临时建立 Classic BT SPP RFCOMM Socket 并在发送后立即关闭，**无常驻连接**；调用时幂等返回 `status="no_persistent_connection"`, `disconnected=false`, `alreadyDisconnected=true`。
- **正常返回（`isError=false`）**：
  - 成功断连：`status="disconnected"`, `disconnected=true`, `alreadyDisconnected=false`, `previousState`, `currentState="DISCONNECTED"`, `autoReconnectPaused`, `autoReconnectPauseMs`
  - 已处于断开状态（幂等）：`status="already_disconnected"`, `disconnected=false`, `alreadyDisconnected=true`
  - 无常驻连接（`receipt_printer`）：`status="no_persistent_connection"`, `disconnected=false`, `alreadyDisconnected=true`, `persistentConnection=false`

### 5.3 `sleep_coffee_machine`（Scope：`control:power`）

- **入参**：`{}`（无参数）
- **Annotations**：`readOnlyHint=false, destructiveHint=true, idempotentHint=true`
- **执行路径**：严格前置校验通过后直接复用 `MobileService.enterSleepNow()` → `NativeDeviceHub.enterSleep()` → `DeviceSession.enterSleep()` → `CoffeeCommands.sleepNow()`，零新增/修改协议报文。
- **正常返回（`isError=false`）**：
  - 成功发送休眠：`status="sleep_requested"`, `sleepSent=true`, `alreadyAsleep=false`, `coffeeState="READY"`, `sleepNowState`, `bleRemainsConnected=true`, `message`（明确提示：**仅发送休眠指令，不等同于断开 BLE 连接；如需彻底断连请另调 `disconnect_device(device="coffee")`**）
  - 已处于休眠态（幂等）：`status="already_asleep"`, `sleepSent=false`, `alreadyAsleep=true`, `bleRemainsConnected=true`
- **状态可观测性（`get_current_status`）**：
  - `machine` 对象向后兼容地提供 `sleepState`（`"awake"` / `"asleep"` / `"unknown"`）与 `asleep`（`false` / `true` / `null`），以及去噪连接状态 `connectionStatus` / `connectionState` 与结构化告警字段；调用方可在休眠前后直接区分空闲清醒、空闲休眠（新鲜或静默）与离线失联，详见第 6 节。

### 5.4 活跃态拦截与错误码矩阵

| 场景 / 状态 | `disconnect_device(coffee)` | `disconnect_device(scale)` | `disconnect_device(label_printer)` | `sleep_coffee_machine` |
|---|---|---|---|---|
| 缺少对应 Scope | JSON-RPC `-32003` (`Forbidden`) | JSON-RPC `-32003` (`Forbidden`) | JSON-RPC `-32003` (`Forbidden`) | JSON-RPC `-32003` (`Forbidden`) |
| 萃取未结束（`STARTING`/`RUNNING`/`STOP_REQUESTED`/`OUTCOME_UNKNOWN`、`scalePreflight`、多段编排活跃） | 拒绝：`extraction_active` | 若目标重量模式启用：拒绝 `target_weight_extraction_active`；否则拒绝 `extraction_active` | 不涉及 | 拒绝：`extraction_active` |
| 手动/拨杆萃取进行中（`manualShotActive`） | 拒绝：`manual_extraction_active` | 若右拨杆目标重量激活：拒绝 `target_weight_extraction_active`；否则拒绝 `manual_extraction_active` | 不涉及 | 拒绝：`manual_extraction_active` |
| 咖啡机预热进行中（`preheatActive`） | 拒绝：`preheat_active`（绝不隐式发取消预热命令） | 允许（若无萃取/去皮） | 不涉及 | 拒绝：`preheat_active` |
| 电子秤独立去皮在途（`WRITING`/`WAITING_ZERO`） | 允许（若咖啡机无活跃事务） | 拒绝：`tare_in_progress` | 不涉及 | 允许（若咖啡机无活跃事务） |
| 机器写入事务在途（杯数归零/睡眠计划/普通设置/分步写/休眠在途） | 拒绝：`machine_write_busy` | 允许（若无萃取/去皮） | 不涉及 | 拒绝：`machine_write_busy` / `sleep_in_progress` |
| 存在待确认恢复标记（未确认萃取/设置/休眠恢复） | 按连接态放行（与 UI 手动断连一致） | 按连接态放行 | 不涉及 | 拒绝：`recovery_required` |
| 存在阻断告警（`alarmBits & 0xBFFF != 0`，如 bit10=`1024`、bit13=`8192`、bit15=`32768`） | 允许断开 BLE | 允许断开 BLE | 不涉及 | 拒绝：`blocking_alarm`（返回 `alarmBits`、`firstBlockingAlarmBit`；仅 bit14=`0x4000` C16 尾水提示放行） |
| 咖啡机未就绪 / 协议不支持（`DISCONNECTED`/`CONNECTING`/`FAILED`/`UNSUPPORTED`） | 已断开返回幂等 `already_disconnected`；其他态可断开 | 不涉及 | 不涉及 | 拒绝：`not_connected` / `firmware_unsupported` / `sleep_not_supported` |
| 遥测非空闲或已过期（`ExtractionTelemetry` / 空 / 超时） | 不拦截 | 不拦截 | 不涉及 | 拒绝：`extraction_active` / `not_idle` / `telemetry_stale` |
| 睡眠态未知（`sleepStateRaw != 0 && != 1`） | 不拦截 | 不拦截 | 不涉及 | 拒绝：`sleep_state_unknown` |
| 已断开 / 已休眠 | 幂等：`already_disconnected` (`isError=false`) | 幂等：`already_disconnected` (`isError=false`) | 幂等：`already_disconnected` (`isError=false`) | 幂等：`already_asleep` (`isError=false`) |
| 标签机正在打印 / 正在连接握手 | 不涉及 | 不涉及 | 拒绝：`print_in_progress` / `connecting_in_progress` | 不涉及 |
| 服务未启动 | 幂等：`already_disconnected` | 幂等：`already_disconnected` | 幂等：`already_disconnected` | 拒绝：`service_unavailable` |

## 6. 连接状态去噪、结构化告警与设备业务事件规范

为消除底层 BLE 重连抖动与原始位图带来的外部 Agent 误判，MCP 输出侧通过纯 Kotlin 状态归一化器（`OpenMcpDeviceStateNormalizer`）统一处理 `get_current_status`、`get_machine_context`、`openhoyi://telemetry/live` 与 `openhoyi://events` / `list_recent_events`，**不修改底层 BLE / `DeviceSession` 状态机**。

### 6.1 连接状态去噪与归一化（咖啡机与电子秤）

- **过渡态彻底过滤**：底层 BLE 握手与重连过程态（`CONNECTING`、`DISCOVERING`、`SUBSCRIBING`、`INITIALIZING`、`SYNCHRONIZING`）及瞬态 `FAILED` **永不外泄**到 MCP 输出字段或事件流。
- **离线防抖与手动断连**：
  - **防抖窗口（10s，`DEFAULT_OFFLINE_DEBOUNCE_MS = 10_000`）**：设备曾在线时，意外断连/重连抖动在 10s 内恢复则保持原在线态（`telemetryFresh=false`，不伪造读数）且不产生上下线事件；超过 10s 未恢复则一次收敛为 `offline` / `OFFLINE` 并发出单条 `device.offline`，后续 `DISCONNECTED` ↔ `FAILED` ↔ `SYNCHRONIZING` 重试循环不再抖动、不重复发事件。
  - **显式手动断连**：通过 `disconnect_device` 或 App 手动断连（`autoReconnectPaused=true` 且底层 `DISCONNECTED`）立即收敛为 `disconnected` / `DISCONNECTED`，不等待 10s 防抖。
- **遥测新鲜度与陈旧 `READY` 修正（15s，`DEFAULT_STALE_TELEMETRY_MS = 15_000`）**：
  - 实时读数新鲜度仍严格沿用 **1.5s**（`fresh` / `telemetryFresh`）；1.5s~15s 宽限覆盖正常 `0x01` 设置回读约 3s 间隙。
  - 超过 **15s** 无新遥测帧时，严格区分三种真实场景，**不再将长时间无帧误报为正常活跃在线 `READY`**：

| 真实场景 | `connectionStatus` / `coffeeStatus` | `connectionState` / `coffeeState` | `sleepState` / `asleep` | `telemetryFresh` (`fresh`) | 说明 |
|---|---|---|---|---|---|
| 正常在线且遥测新鲜（≤ 1.5s） | `"ready"` | `"READY"` | `"awake"`/`false`（或未知 raw 时 `"unknown"`/`null`） | `true` | 活跃待机或萃取中 |
| 正常在线短暂回读间隙（1.5s–15s） | `"ready"` | `"READY"` | `"unknown"` / `null` | `false` | 实时读数置 `null`，不误报离线 |
| 物理休眠且持续发 `0x40(sleep=1)`（≤ 15s） | `"asleep"` | `"READY"` *(兼容 PR #348)* | `"asleep"` / `true` | ≤ 1.5s 为 `true` | BLE 在线且机器休眠 |
| **物理静默休眠（`sleep=1` 后 > 15s 无新帧，如 33 分钟）** | **`"asleep"`** | **`"ASLEEP"`** | **`"asleep"` / `true`** | **`false`** | 明确表达休眠+遥测过期，不再误报 `READY`，不误发 `device.offline` |
| **非休眠长时间无新遥测帧（> 15s）** | **`"offline"`** | **`"OFFLINE"`** | `"unknown"` / `null` | **`false`** | 归一化为离线并附 `telemetryAgeMs`，触发 `device.offline(reason="telemetry_stale")` |
| 意外断连/重试超时（≥ 10s） | `"offline"` | `"OFFLINE"` | `"unknown"` / `null` | `false` | 离线重试抖动全部折叠为稳定 `offline` |
| 未连接 / 手动断连 | `"disconnected"` | `"DISCONNECTED"` | `"unknown"` / `null` | `false` | 稳定已断开状态 |
| 协议/固件不支持 | `"unsupported"` | `"UNSUPPORTED"` | `"unknown"` / `null` | `false` | 不可控状态 |

蓝牙电子秤（`scale`）采用同等过渡态过滤、10s 防抖、15s 陈旧判定与手动断连语义（状态域为 `ready` / `offline` / `disconnected` / `unsupported`），零破坏既有 `weightGrams` / `flowGramsPerSecond` / `batteryPercent` 读数。

### 6.2 结构化告警与时效语义（单一事实源 `CoffeeAlarmCatalog`）

App（`MachineAlarms`）与 MCP 共享 `:device-session` 中的纯 Kotlin 位表 `CoffeeAlarmCatalog` 及 `CoffeeAlarmPolicy.BLOCKING_MASK`（`0xBFFF`）：
- **阻断告警（`blocking=true`, `severity="blocking"`）**：bits 0–13（`C1`–`C14`）及未知高位 `bit15`（`0x8000` / `32768`）。
- **非阻断预警（`blocking=false`, `severity="warning"`）**：仅 bit 14（`0x4000` / `16384` / `C16` 水箱液位尾水预警，跳过 `C15` 沿用历史编号）。

`get_current_status`（`machine` 对象内）、`openhoyi://telemetry/live` 与 `get_machine_context` 统一输出以下字段（以 `9216 = 0x2400 = C11 | C14` 为例）：

```json
{
  "alarmBits": 9216,
  "alarmHex": "0x2400",
  "alarmFresh": true,
  "alarmAgeMs": 320,
  "alarmBlocking": true,
  "activeBlockingAlarms": ["C11", "C14"],
  "alarms": [
    {
      "bit": 10,
      "mask": 1024,
      "code": "C11",
      "key": "water_tank_empty",
      "blocking": true,
      "severity": "blocking",
      "message": "Water tank empty",
      "localizedMessage": "水箱缺水"
    },
    {
      "bit": 13,
      "mask": 8192,
      "code": "C14",
      "key": "steam_hot_water_lever_triggered",
      "blocking": true,
      "severity": "blocking",
      "message": "Steam/hot water lever accidentally triggered; return to OFF",
      "localizedMessage": "蒸汽/热水拨杆误触发；推回 OFF 档"
    }
  ]
}
```

- **时效与阻断区分（重点：萃取中 `0x80` 帧不含告警位）**：
  - `alarmBits` 仅来自 `0x40` 待机帧，萃取期间仅收到 `0x80` 帧时 `alarmBits` 保留萃取前最后一次 `0x40` 观测值，同时 `alarmAgeMs` 基于最近 `0x40` 时间戳持续增长，超过 1500ms 后 `alarmFresh` 变为 `false`。
  - **`alarmBlocking` 与 `activeBlockingAlarms` 仅在 `alarmFresh=true` 且存在阻断位时反映当前有效阻断**；当 `alarmFresh=false`（陈旧历史位）或仅置位 `C16`（`16384`）时，`alarmBlocking=false` 且 `activeBlockingAlarms=[]`，而 `alarms` 仍保留最近观测位的解码语义以便排查，客户端应以 `alarmFresh` 与 `activeBlockingAlarms` 区分实时阻断与历史旧位。

### 6.3 去噪设备与告警业务事件（`openhoyi://events` / `list_recent_events`）

| 事件类型 | 触发条件 | 关键 `summary` 字段 | 防抖 / 防误报保证 |
|---|---|---|---|
| `device.online` | 咖啡机或电子秤从离线/断开进入在线态（`ready` 或 `asleep`） | `device`（`"coffee"`/`"scale"`）、`status`、`previousStatus`、`message`、`localizedMessage`；咖啡机另含 `sleepState`、`asleep` | 10s 防抖窗口内恢复不重发；重连过渡态不触发 |
| `device.offline` | 咖啡机或电子秤真实离线（意外断连超过 10s、非休眠遥测超时 > 15s、显式手动断连或固件不支持） | `device`、`status`、`previousStatus`、`reason`（`"connection_lost"`/`"telemetry_stale"`/`"disconnected"`/`"unsupported"`）、`telemetryAgeMs`、`message`、`localizedMessage` | 离线重试循环零重复；物理静默休眠不误发离线 |
| `alarm.raised` | 新鲜 `0x40` 帧中某告警位从 `0` 置 `1`（覆盖阻断告警与 `C16` 非阻断预警） | `device="coffee"`、`bit`、`mask`、`code`、`key`、`blocking`、`severity`、`message`、`localizedMessage`、`alarmBits`、`alarmHex` | 连续相同 `0x40` 帧不重复触发；10s 防抖内短暂断连重连不重发 |
| `alarm.cleared` | 新鲜 `0x40` 帧中已触发告警位从 `1` 复归 `0` | 同 `alarm.raised`（其中 `alarmBits`/`alarmHex` 为复归后的当前掩码） | 萃取中仅收 `0x80` 帧导致 `alarmFresh=false` 时**绝不误发 `alarm.cleared`**；断连离线不误发 `alarm.cleared` |

## 7. 高级曲线（Schema 4 液重优先热切）与复盘证据对齐规范

外部 MCP 与内置 HOYI.AI 共享同一套查询、复盘证据、提案归一化与硬件安全门禁，保证两端行为 100% 一致：

- **列表查询与防截断分页（`list_curves`）**：
  - 返回全部本地自定义曲线（`draft-*`，含 Schema 1–4）、4 条内置只读高级模板（`adv-preset-*`，`origin="advanced_preset"`）与原厂曲线（`factory-v3-*`）。
  - 支持可选 `mode` 精确筛选：`"traditional"`（仅传统 Schema 1–3 / 原厂曲线）或 `"advanced"`（仅 Schema 4 高级曲线与 `adv-preset-*`）。
  - 为防止 18–20 段高级曲线触碰列表单页 6000 字符上限，列表页对超过 6 段的高级曲线返回前 6 段紧凑预览并标记 `stagesTruncated=true`、`totalStages=N`（单条超长时自动回退无 `recipe` 摘要且绝不截空死循环）；读取完整 1–20 段配置统一调用 `get_curve_document(id)`（单文档支持最高 24 KiB）。
- **文档读取与另存模板（`get_curve_document`）**：
  - 支持 `draft-<UUID>`（返回完整 Schema 1–4 `document`，高级曲线附带 `isAdvanced=true`）、`factory-v3-001..100` 与 `adv-preset-*`（返回 `readOnly=true`、`origin="advanced_preset"` 与去 `id` 的 `copyTemplate`）。
  - `adv-preset-*` 亦可用于豆仓 `defaultCurveId` 绑定，且永不允许被覆盖或删除。
- **提案与写入归一化 + 硬件红线（`propose_custom_curve` / `save_custom_curve`）**：
  - 支持 `create`、`replace`（`draft-*`）与 `copy_from_factory`（`sourceId` 同时接受 `factory-v3-*` 与 `adv-preset-*`）；单次提案入参上限 16 KiB。
  - **Schema 4 自动归一化**：提交 `schema=4` 时可省略兼容旧字段（`stages`、`controlMode`、`targetHundredthsGram`、`totalWaterLimitMl`）、`advancedProfile.compensationHundredthsGram`（默认 `0`）与段名 `name`（默认 `""`），服务端基于 `advancedProfile` 自动派生规范字段；同时 100% 兼容完整 Schema 4 JSON。
  - **严格硬校验（复用 `AdvancedCurveProfile.validate()` + `permitsHotSwitchParameters()`）**：
    - 整条曲线唯一固定水温 `temperatureC`（`75..105 °C`，不支持中段变温）；
    - 段数 `1..20`，支持 `pressure_constant`（1.0–12.0 bar）、`pressure_follow`（1.0–12.0 bar）、`flow`（1.0–10.0 mL/s）、`bloom`（停泵闷蒸，`targetTenths` 必须为 `0` 且 `exitType` 必须为 `"time"`）；
    - 切段条件为单段单条件：`weight`（`50..20000` 百分克、0.1 g 步进、跨段严格递增）、`time`（`1..120` s）、`water`（`50..3000` 十分毫升、1 mL 步进）；
    - 末段为 `weight` 时 `compensationHundredthsGram < finalWeight`；总安全水量预算硬上限 `500 mL`；
    - **禁止静默降级**：`replace` 已有 Schema 4 高级曲线时，严禁以不含 `advancedProfile` 的传统 Schema 1–3 覆盖；允许传统曲线升级为 Schema 4；高级曲线仅 App 运行（不可写物理拨杆、不可嵌套进 `curve_sequences`）。
- **冲煮复盘证据（`list_extraction_history` & `get_extraction_samples`）**：
  - `list_extraction_history`（含 `limit <= 10` 与 `limit > 10` 两条分页路径）统一输出白名单化的 `stopReason`（如 `TARGET_WEIGHT`、`STAGE_COMPLETE`、`SCALE_UNAVAILABLE`、`MANUAL`、`SAFETY_TIMEOUT`、`SAFETY_WATER`、`SCALE_DISCONNECTED` 及编排终态码，绝不泄露原始内部错误文本）。
  - `get_extraction_samples` 自动附带高级热切萃取持久化的 `stageMarkers`（`[{stageNumber, elapsedMs, summary}]`），无切段记录的历史杯次省略该字段，保持 100% 向后兼容。
