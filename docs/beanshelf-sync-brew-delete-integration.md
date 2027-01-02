# 豆仓（BeanShelf）删除冲煮记录退豆同步对接指南

本文档面向 **豆仓 App（`com.cjz.beanshelf`）维护者**，说明在用户删除冲煮记录并退回豆子库存时，如何通过局域网同步协议（`beanshelf-sync-sdk`）将退豆事件可靠同步至 OpenHOYI，使双方库存、冲煮绑定状态及豆子在库状态保持一致。

## 1. 背景与根因

此前在豆仓 App 中删除冲煮记录后，豆仓本地豆子余量会增加，但同步至 OpenHOYI 后库存未回加，主要原因有四类：

1. **删除 OpenHOYI 同步过来的冲煮记录缺少反向退豆通道**：此前 `POST /v1/sync/brews` 仅支持服务端向客户端下发 `revertedShots`，客户端删除 OpenHOYI 萃取记录后没有字段可通知服务端执行 `shot-revert:<shotId>`。
2. **删除豆仓本地/手冲记录未上报正向退豆流水，或被历史时间戳守卫拦截**：若删除的是建联前记录、且回传的 `occurredAtMs` 早于建联时间超过 5 分钟，旧版 `sync/ledger` 会将其视为历史流水吞掉。
3. **`linkId` 前缀不一致**：OpenHOYI 创建并导出给豆仓的豆子规范 `linkId` 为 `hy:<localBatchId>`；若豆仓流水误用 `bs:<externalBeanId>`，旧版服务端查不到映射会跳过该流水。
4. **0g 已喝完/归档批次未自动恢复在库**：豆子喝到 0g 归档为 `DONE` 后，即使余额因退豆重新变为 `> 0`，若豆仓未同时推送更新的 `storageStatus=STOCK`，OpenHOYI 端仍停留在归档态。

本次更新在 **OpenHOYI 服务端 + `beanshelf-sync-sdk`** 完成了完整协议与状态机支持；豆仓 App 按本文档接入后即可彻底解决上述问题。

---

## 2. 两条删除路径（必须按记录来源二选一）

当用户在豆仓中删除一条冲煮记录，且**本次删除操作在豆仓本地确实退回了豆子库存**时，按该冲煮记录的来源选择对应通道：

| 冲煮记录来源 | 上报通道 | 核心字段 | 说明 |
|---|---|---|---|
| **A. OpenHOYI 同步过来的萃取记录**（本地持有 OpenHOYI `shotId`） | `POST /v1/sync/brews` | `clientRevertedShots` | **推荐且唯一路径**：服务端按 `shot-dose:<shotId>` 精确退回对应豆量、写入规范 `shot-revert:<shotId>`、解除 `BrewJournal` 豆子绑定，并自动向其他已配对的豆仓设备广播 `revertedShots` |
| **B. 豆仓本地创建的冲煮记录**（手冲 / 其它设备，无 OpenHOYI `shotId`） | `POST /v1/sync/ledger` | `clientEvents`（`deltaMg > 0`） | 发送一条正向退豆流水（`kind = "REFUND"`，推荐 `eventId = "cellar-revert:<localBrewId>"`） |

> **关键防重规则**：
> 1. **禁止同一条 OpenHOYI 萃取记录同时走通道 A 和通道 B**，否则 OpenHOYI 会先在 `sync/ledger` 加一次豆量，又在 `sync/brews` 写 `shot-revert:<shotId>` 再加一次导致双倍退豆。
> 2. **仅删除记录但不退豆时（如用户关闭“退还豆量”选项）**：**不要**发送 `clientRevertedShots`，也**不要**发送正向退豆流水。

---

## 3. 能力协商与版本兼容

先通过 `GET /v1/hello` 检查服务端 `capabilities`：

```json
{
  "protocolVersion": 1,
  "minCompatibleVersion": 1,
  "capabilities": [
    "bean_v3",
    "ledger_v1",
    "brew_v1",
    "brew_revert_v1",
    "client_brew_revert_v1",
    "telemetry_summary_v1"
  ]
}
```

- 若 `capabilities` 包含 **`"client_brew_revert_v1"`**：
  - 通道 A 使用 `POST /v1/sync/brews` 的 `clientRevertedShots` + `appliedClientRevertShotIds`。
  - 通道 B 使用 `POST /v1/sync/ledger` 发送 `kind = "REFUND"`（或 `"ADJUST"`）的正向退豆流水。
- 若对接**旧版 OpenHOYI**（`capabilities` 不含 `"client_brew_revert_v1"`）：
  - 旧版 OpenHOYI 会静默忽略未知字段 `clientRevertedShots` 且不返回 `appliedClientRevertShotIds`（不会报错或破坏同步）。
  - 豆仓对未收到 `appliedClientRevertShotIds` 确认的待退豆项：
    - 选项 1（最稳妥，推荐）：继续保留在待上报队列，待用户升级 OpenHOYI 后自动补发；或
    - 选项 2（兜底兼容旧版）：仅在检测到服务端不含 `client_brew_revert_v1` 且该笔 OpenHOYI 萃取确实扣减过库存（`deductedDoseMg > 0` 且未结算过）时，降级通过 `POST /v1/sync/ledger` 发送一条 `eventId = "cellar-log:refund-<shotId>"`、`kind = "ADJUST"`、`deltaMg = +deductedDoseMg`、`occurredAtMs = deleteTimeMs`（务必使用**删除时刻的当前时间戳**，避免触发旧版建联前时间戳过滤）的正向流水；降级发送并收到 `appliedClientEventIds` 确认后，**切勿**在后续升级后再重复走 `clientRevertedShots`。
- 旧版豆仓客户端对接新版 OpenHOYI：不传 `clientRevertedShots` 完全兼容，服务端默认按空列表处理。

---

## 4. 通道 A：删除 OpenHOYI 同步冲煮记录（`POST /v1/sync/brews`）

### 4.1 协议格式

请求体新增可选数组 `clientRevertedShots`（复用现有 `RevertedShotDto` 结构）：

```json
{
  "peerId": "bs-cli-phone-01",
  "sessionId": "sess-xxxx",
  "sinceBrewSeq": 12,
  "clientNoteUpdates": [],
  "clientRevertedShots": [
    {
      "shotId": "shot-20261231-001",
      "revertEventId": "cellar-revert:shot-20261231-001",
      "revertedAtMs": 1767235200000
    }
  ]
}
```

字段说明：

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `shotId` | `String` | 是 | OpenHOYI 下发该冲煮记录时的原始 `BrewRecordDto.shotId`（trim 后非空） |
| `revertEventId` | `String` | 建议填写 | 客户端本地退豆事件 ID，建议格式 `cellar-revert:<shotId>`（服务端落盘时会生成规范事件 ID `shot-revert:<shotId>` 保证双端并发幂等） |
| `revertedAtMs` | `Long` | 建议填写 | 用户在豆仓执行删除的 UTC 毫秒时间戳；`<= 0` 时服务端自动回退为服务端当前时间 |

响应体新增 `appliedClientRevertShotIds`：

```json
{
  "brewSeq": 13,
  "brews": [],
  "revertedShots": [],
  "noteUpdatesFromServer": [],
  "appliedClientRevertShotIds": [
    "shot-20261231-001"
  ]
}
```

### 4.2 使用 `beanshelf-sync-sdk` 接入

新版 `openhoyi-beanshelf-sync-sdk.jar` 在 `SyncClientEngine.SyncClientDelegate` 中新增了两个带默认实现的回调方法（源码与二进制向后兼容，不破坏现有实现）：

```java
// 1. 返回尚未被该 serverId ACK 的“用户在豆仓删除的 OpenHOYI 冲煮记录”队列
@Override
public List<SyncDtos.RevertedShotDto> collectClientRevertedShots(String serverId) {
    // 返回本地 outbox 中待上报的 RevertedShotDto(shotId, "cellar-revert:" + shotId, deletedAtMs)
}

// 2. 服务端已幂等落盘并确认后回调，豆仓从本地 outbox 中移除这些 shotId
@Override
public void onClientRevertedShotsApplied(String serverId, List<String> appliedShotIds) {
    // 清理对应 serverId 的待退豆队列；未在列表中的保留待下次重试
}
```

`SyncClientEngine.SyncReport` 同步新增 `public int clientRevertedShotsAcked` 用于 UI 展示本次确认退豆条数。

### 4.3 服务端行为与幂等保证

收到 `clientRevertedShots` 中的每条 `shotId` 后，OpenHOYI 服务端执行以下幂等逻辑：

1. **精确按原扣减额退回**：查找本地 `shot-dose:<shotId>` 扣豆事件；若存在且尚无 `shot-revert:<shotId>`，写入 `shot-revert:<shotId>`（`deltaMg = +abs(consume.deltaMg)`，reason = `"豆仓删除冲煮记录退豆"`）。
2. **双端并发删除/退豆绝不双倍退豆**：若 OpenHOYI 本地此前已先执行过退豆（`shot-revert:<shotId>` 已存在），服务端不会二次加豆，仍将该 `shotId` 放入 `appliedClientRevertShotIds` 正常 ACK。
3. **未扣过库存的记录绝不凭空造豆**：若该 `shotId` 在 OpenHOYI 原本没有 `shot-dose:<shotId>` 扣豆事件（例如关联时余额不足未扣豆），服务端不增加库存，仅解除 `BrewJournal` 绑定并返回 ACK。
4. **解除萃取日志关联**：清空 `BrewJournal` 中该 `shotId` 的 `beanId` / `beanName` / `doseMg`，保留风味笔记、评分与原始曲线数据。
5. **同端零回声、多端自动收敛**：
   - 发起删除的这台豆仓设备（`peerId`）：OpenHOYI **不会**在本次或后续 `sync/brews` 的 `revertedShots` 中回传该 `shotId`，也**不会**在后续 `sync/ledger` 的 `serverEvents` 中回传 `shot-revert:<shotId>`。
   - 其它已配对的豆仓设备（如用户的另一台手机）：下次同步时会在 `sync/brews` 的 `revertedShots` 收到该 `shotId`，自动完成多端状态收敛。
6. **并发冲突说明**：若用户先在 OpenHOYI 退了豆，在尚未同步前又在豆仓删了同一条记录，由于 `sync/ledger` 在 `sync/brews` 之前执行，建议豆仓客户端在 `applyServerLedgerEvents` / `applyBrewsFromServer` 中也按 `shotId` 对本地已删除记录做幂等去重（SDK 的 `SyncClientEngine` 默认已在 `sync/ledger` 中过滤带 `shotId` 的流水，不会下发给 `nonShotServerEvents`）。

---

## 5. 通道 B：删除豆仓本地/手冲冲煮记录（`POST /v1/sync/ledger`）

对于豆仓本地创建的冲煮记录（无 OpenHOYI `shotId`），删除并退回库存时，豆仓应在本地 outbox 写入一条**正向退豆流水**，并在 `POST /v1/sync/ledger` 的 `clientEvents` 中上报：

```json
{
  "peerId": "bs-cli-phone-01",
  "sessionId": "sess-xxxx",
  "sinceServerEventSeq": 45,
  "clientEvents": [
    {
      "eventId": "cellar-revert:local-brew-9527",
      "linkId": "bs:1001",
      "kind": "REFUND",
      "deltaMg": 15000,
      "occurredAtMs": 1767235200000,
      "shotId": null,
      "reason": "删除手冲冲煮记录退豆"
    }
  ]
}
```

### 5.1 字段与幂等 Key 规范

| 字段 | 规范要求 |
|---|---|
| `eventId` | **全局唯一且稳定不变**（用于重传幂等）。推荐前缀 `cellar-revert:<localBrewId>`（SDK 常量 `SyncProtocol.EVENT_PREFIX_CELLAR_REVERT`），也可使用 `brew-delete:<id>` 或 `cellar-log:refund-<id>` / `cellar-log:revert-<id>`。重试时必须复用同一个 `eventId`，收到 `appliedClientEventIds` 包含该 ID 后方可出队。 |
| `linkId` | 优先传该豆子的规范 `linkId`（豆仓创建的为 `bs:<externalBeanId>`，OpenHOYI 导出的为 `hy:<localBatchId>`）。OpenHOYI 现已在 `sync/beans` 中自动回填 `externalBeanId`，即使 OpenHOYI 导出的豆子在流水中误传 `bs:<externalBeanId>` 也能正确兜底解析。 |
| `kind` | 推荐使用 `"REFUND"`（SDK 常量 `SyncProtocol.LEDGER_KIND_REFUND`）；兼容 `"ADJUST"`。 |
| `deltaMg` | 必须为正整数（毫克，如 15.5g 传 `15500`）。`deltaMg == 0` 会被忽略。 |
| `occurredAtMs` | 强烈建议传**执行删除操作的当前 UTC 毫秒时间戳**（而非原冲煮记录的创建时间）。即使误传了建联前的旧时间戳，只要满足显式正向退豆判定（`deltaMg > 0` 且 `kind == "REFUND"` 或 `eventId` 为 `cellar-revert:` / `brew-delete:` / `cellar-log:refund*` / `cellar-log:revert*`），OpenHOYI 也会绕过历史流水时间守卫正常入账（而历史负向扣豆仍会被守卫拦截，防止建联前重复扣豆）。 |
| `reason` | 建议填写简短可读中文说明（如 `"删除手冲记录退豆"`）。即使传 `null`、空串或纯空白，服务端也会自动回退为 `"来自豆仓同步流水"`，不会触发校验失败（HTTP 400）。 |

### 5.2 回声抑制保证

- OpenHOYI 会持久化记录每个 `peerId` 提交成功的 `clientSubmittedEventIds`（即使自定义了非 `cellar-log:` 前缀的 `eventId`），在本次及后续所有 `sync/ledger`（包括 `session/commit` 前异常断网重连重放旧 `sinceServerEventSeq`）中都**绝不会**将客户端自己提交的退豆流水通过 `serverEvents` 回声发回给该客户端。

---

## 6. 边界规则：0g 已喝完/归档豆子恢复与软删除保护

当某款豆子此前已喝到 `0g` 并在 OpenHOYI 处于 **已喝完/归档（`storageStatus = "DONE"`, `archived = true`）** 状态时：

1. **自动恢复在库**：无论通过通道 A（`clientRevertedShots`）还是通道 B（`sync/ledger` 正向退豆流水），只要退豆使 OpenHOYI 批次余量从 `<= 0` 变为 **`> 0`**，OpenHOYI 会**自动调用 `restore` 将其恢复为在库状态（`storageStatus = "STOCK"`, `archived = false`）** 并刷新 `storageStatus` 的 LWW 时间戳。
   - 豆仓侧也建议在本地退豆使 0g 已喝完豆子恢复在库时，同步更新本地 `storageStatus = "STOCK"` 与 `fieldUpdatedAtMs["storageStatus"]`，确保双向 UI 即时一致。
2. **绝不复活软删除批次**：若该批次在 OpenHOYI 中已被用户主动**软删除（`deleted = true`）**，即使收到退豆事件，OpenHOYI 也**绝对不会**将其恢复为在库，批次保持 `deleted = true` / `archived = true` / `DONE`，且不会重新导出为活跃豆子。
3. **不越权修改冷冻态或非空手动归档豆**：若批次处于 `FROZEN`（冷冻归档）或原本余额 `> 0` 被用户手动归档，退豆不会擅自修改其 `storageStatus`。

---

## 7. 推荐联调验收清单（豆仓侧）

1. **OpenHOYI 萃取记录删单退豆**：OpenHOYI 扣 18g 同步至豆仓 -> 豆仓删除该记录并退豆 -> 再次同步 -> 验证 OpenHOYI 余量 +18g、`BrewJournal` 解除豆子绑定、再次同步不会双倍加豆也不会把已删记录重新下发回豆仓。
2. **豆仓手冲记录删单退豆**：豆仓手冲扣 15g 同步至 OpenHOYI -> 豆仓删除该手冲记录 -> 再次同步 -> 验证 OpenHOYI 余量 +15g，且后续重试同步不产生 `serverEvents` 回声。
3. **0g 已喝完豆子退豆恢复**：豆子喝至 0g 归档为 `DONE` -> 豆仓删除最后一笔冲煮记录退回 18g -> 同步后 OpenHOYI 自动恢复 `STOCK` 且余额 18g。
4. **双端并发删单/退豆**：OpenHOYI 与豆仓离线各自退同一笔 `shotId` -> 同步后余额精准收敛，无双倍退豆。
5. **仅删记录不退豆**：豆仓删除冲煮记录但用户选择不退还豆量 -> 豆仓不发 `clientRevertedShots` 也不发正向退豆流水 -> 同步后 OpenHOYI 余额保持不变。
6. **旧版 OpenHOYI 降级兼容**：连接不含 `client_brew_revert_v1` 能力的旧版 OpenHOYI 时同步不报错、不崩溃。
