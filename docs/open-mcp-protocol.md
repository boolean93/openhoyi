# OpenHOYI 开放化架构与 MCP 协议参考（Phase 1 / 2 / 3）

本文档描述 OpenHOYI 内置 **Open MCP Server（Streamable HTTP + SSE）** 的协议规范、能力边界、发现与授权机制及接入方式。

## 1. 架构与隔离

- **独立模块 `open-mcp-core`**：纯 Kotlin / JDK 轻量实现（零额外第三方运行时依赖），不侵入 `beanshelf-sync-sdk`，保证豆仓独立 SDK 保持精简与零回归。
- **独立开关、独立端口、独立 mDNS**：
  - 豆仓同步：Formal `19731` / Mock `19732`，`_openhoyi-sync._tcp.`（HMAC 签名，零改动）。
  - 开放 MCP 服务：Formal `19733` / Mock `19734`，`_openhoyi-mcp._tcp.`（Bearer Token + Scope）。
- **单 Server 多 Client**：同一端口并发服务多个外部客户端（如 Muse、Claude Desktop、Cursor、本地脚本），每客户端拥有独立 Bearer Token、独立 Scope 与独立可吊销状态。
- **安全红线**：严禁通过网络接口控制咖啡机硬件（启停萃取、预热、调温、改睡眠计划、清零杯数）、修改首页快捷槽位、控制电子秤/标签打印机或读取敏感凭据。

## 2. 发现与双入口授权

1. **入口一：局域网发现 + 6 位 PIN 配对审批（豆仓同款体验）**
   - mDNS 广播 `_openhoyi-mcp._tcp.`（TXT 含 `v`、`sid`、`app`、`bt`、`dn`、`path=/v1/mcp`），设置页同步展示 6 位动态 PIN（60s TTL、连续失败 5 次锁定 5 分钟）与离线配对二维码（`openhoyi://mcp-pair?...`）。
   - 配对端点：
     - `GET /v1/mcp-pair/hello`
     - `POST /v1/mcp-pair/request`（提交 `pin`、`clientId`、`clientDeviceName`、`requestedScopes`）
     - App 端审批（默认仅勾选 `read`，用户显式勾选授予的额外 Scope）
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

- `POST /v1/mcp`：JSON-RPC 2.0（`initialize`、`ping`、`tools/list`、`tools/call`、`resources/list`、`resources/read`、`resources/subscribe`、`resources/unsubscribe`）。`tools/list` 按当前 Token 的已授 Scope 动态裁剪，且每个工具带 `inputSchema` 与 `annotations`（`readOnlyHint` 等）。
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

所有提案与直写操作均记录在本地有界「写入审计日志」（`open_mcp_audit_v1.json`），Bearer Token 仅以 SHA-256 哈希保存且不纳入应用备份导出。
