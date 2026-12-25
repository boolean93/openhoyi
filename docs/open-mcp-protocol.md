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
  - `openhoyi://events`：持久化业务事件流（`shot.completed`、`shot.updated`、`shot.reverted`、`proposal.resolved`），带单调序号 `id: <seq>`，重连带 `Last-Event-ID` 自动补推断线漏掉的事件。
  - `openhoyi://telemetry/live`：萃取中 ~1 Hz 节流实时遥测流（需通过 `resources/subscribe` 或查询参数 `?telemetry=1` 订阅；慢客户端自动丢弃旧帧保最新帧）。
- `DELETE /v1/mcp`：主动销毁 `Mcp-Session-Id` 会话与关联 SSE 连接。

## 4. Scope 与全量工具

| Scope | 默认 | 工具 / 资源 |
|---|---|---|
| `read` | 默认勾选 | `get_current_status`、`get_machine_context`、`list_extraction_history`（支持 `sinceMs`/`updatedSinceMs`）、`get_extraction_samples`、`get_shot_ai_review`、`list_recent_events`、`list_beans`、`get_bean_detail`、`list_bean_ledger`、`list_curves`、`get_curve_document`、`list_curve_sequences`、`get_curve_sequence_document`、SSE 资源 `openhoyi://events` 与 `openhoyi://telemetry/live` |
| `propose` | 默认关闭 | `propose_brew_review`、`propose_bean_entry`、`propose_custom_curve`、`propose_curve_sequence`、`get_proposal_status`（入本地「待审外部提案收件箱」，点开进原生编辑页手动点保存生效） |
| `write:notes` | 默认关闭 | `update_brew_review`（走 `BrewJournal.editUserNotes` 刷新 `notesUpdatedAtMs` 兼容豆仓 LWW，并触发 `shot.updated`） |
| `write:beans` | 默认关闭 | `upsert_bean_batch`、`adjust_bean_stock`（幂等防负余额）、`set_prepared_dose`（全部走 `BeanInventory` / `BeanMetadataStore` / `BeanPreparation` 领域接口） |
| `write:curves` | 默认关闭 | `save_custom_curve`、`save_curve_sequence`（复用完整安全参数校验，仅写 `draft-*` / `seq-*`，绝不修改工厂曲线、槽位或下发机器） |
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
  - `machine` 对象向后兼容地提供 `sleepState`（`"awake"` / `"asleep"` / `"unknown"`）与 `asleep`（`false` / `true` / `null`），调用方可在休眠前后直接区分空闲清醒与空闲休眠，同时不改变既有 `connectionState` 与 `observedMode`（`"idle"` / `"extraction"` / `"unknown"`）语义。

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
