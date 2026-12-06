# BLE 协议参考文档

- 需求与范围：把 HOYI 咖啡机与蓝牙秤的链路事实从代码与实机记录中整理成可独立阅读的参考文档，
  供后续非 Android 主机（ESP32 / Home Assistant bridge）复现。**只写文档，不改代码、不改 CI。**
  产出两份：机器侧 `docs/coffee-machine-ble-protocol.md`、秤与联动侧 `docs/scale-ble-protocol.md`，
  两者互相链接。
- 来源分支/基线提交：develop `0717262cdee3e4373844532aba84de3808d630ed`。
- 工作分支：`docs/ble-protocol-reference`。
- PR目标：develop。
- 改动文件与步骤：
  1. `docs/coffee-machine-ble-protocol.md`：GATT 三 UUID、无配对、20 字节单写、认证 `0x01`→`0x83` 就绪时序、
     上行 `0x83`/`0x40`/`0x80` 与睡眠双段、全部已验证下行命令、控制门禁、告警位图、未知项。
  2. `docs/scale-ble-protocol.md`：11 个秤协议 ID 的端点与能力矩阵、BOOKOO 帧格式、
     其它品牌单位确认陷阱、单槽位连接管理、读数业务资格、去皮→启动→到重停液的联动状态机。
  3. 本规划。
  内容来源为 `protocol-core`、`device-session`、`bluetooth-android` 现有实现与
  `docs/history/.../native-protocol/`、`docs/protocol-safety-gates.md`、`docs/alpha-acceptance.md`、
  `docs/plans/scale-target-weight.md` 等既有记录，**不新增抓包，不新增设备写入**。
- 推送与合并：检查工作树 → 本地文档白名单快速检查 → 普通推送 `docs/ble-protocol-reference`
  → `./scripts/create-pr` 建 PR → `branch-policy`、`verify` 通过后合并。不直推 main/develop，不强推。
- 验证证据：文档白名单路径（仅 `docs/**/*.md`），`./scripts/create-pr --check-only` 记录的快速检查结果；
  正文引用实际命令输出。未运行 Gradle/AVD，纯文档改动无对应设备证据。
- 协议与设备风险：**无代码、无报文、无门禁、无队列、无持久未验证记录改动。**
  文档本身把「已实测 / 仅代码 / 仅旧客户端文档 / 未验证」分开标注，并显式列出未验证项
  （BOOKOO 之外无实机、目标液重自动停止无实机停水、`0x80` 部分字段语义未知等），
  不把静态整理提升为硬件验收。风险在于读者可能把文档当作厂商协议——已在两份文档开头声明来源与证据等级。
- 发布：不发版。不改版本、签名、包名、versionCode，不构建 APK，不安装、不操作设备。
- 回退：revert 对应提交即可；纯新增文档，不涉及数据迁移、不涉及已有记录。
- 未完成与阻塞：无实机复核本轮文档；后续若新增抓包或固件版本，需按文档内「未验证清单」逐项更新。
