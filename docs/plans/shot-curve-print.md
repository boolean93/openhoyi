# 曲线打印与出杯小票功能

- 需求与范围：调研 Decent `PrintTheShot` 插件生态（Tcl/Decaid 上传脚本 + 外部 Python/Capacitor 服务端，GPL-3.0 协议且强依赖外部局域网服务，无法直接移植），在 OpenHOYI 原生自研开箱即用的「曲线打印 / 出杯小票」工作台（`ShotPrintActivity`）。支持 80mm 宽幅（576 dots）与 58mm 便携（384 dots）横版黑白热敏票面实时预览、四线型单色实测曲线（压力实线、水流速长虚线、称重流速/液重点线、水温点划线）、门店出品署名记忆、品鉴复盘开关，以及经典蓝牙 SPP ESC/POS 直连打印（自动旋转 90° 分段光栅输出与切刀指令）、Android `PrintManager` 系统打印/导出 PDF、一键分享高清小票图片三条原生通道。
- 来源分支/基线提交：`develop` + `9789149f34914ebf3da6b58b5c6345cdd89850a6`。
- 工作分支：`feature/shot-curve-print`。
- PR目标：`develop`（依照 [Git 工作流](../git-workflow.md) 与 [规划模板](task-template.md)，待用户确认交付效果后再推送与创建 PR）。
- 改动文件与步骤：
  - 新增 `EscPosThermalEncoder.kt`：1-bit MSB 单色二值化光栅打包、横版转卷筒 90° 逐点旋转、分段 `GS v 0` ESC/POS 编码与走纸切纸指令。
  - 新增 `ShotPrintReceipt.kt`：纸张规格、打印偏好存储、严格基于真实采样与日志构建的 `ShotPrintModel`（不伪造未观测液重或流速，保留未确认状态提示）。
  - 新增 `ShotReceiptRenderer.kt`：203dpi 热敏黑白画布渲染器与自适应比例预览控件 `ShotReceiptPreviewView`（针对门店 58mm/80mm 热敏实测放大票面字号，正文与刻度采用 400 字重、标题控制在 500 字重避免热敏晕墨发黑）。
  - 新增 `ShotPrintTransport.kt`：经典蓝牙 SPP 热敏打印机枚举与发送、`PrintManager` 矢量 PDF 文档适配器、`MediaStore`/SAF 小票 PNG 分享导出。
  - 新增 `ShotPrintActivity.kt`：复用 `TaskWorkspaceLayout` 与 `PageBackdrop` 的双栏/竖屏自适应打印工作台（左栏内嵌票纸衬框保留背景留白，右栏置顶打印与分享主次操作并精简票面设置），注册到 `mobile/src/main/AndroidManifest.xml`。
  - 更新 `HomeVisualIcon.kt`、`HistoryDetailContent.kt` 及中英文资源目录：历史预览保持曲线卡头纯净并通过右上角更多菜单提供「打印曲线」，萃取详情页在底部读数右侧辅助栏并列提供「打印曲线」，并补充针对性单测。
- 推送与合并：检查工作树 → 本地全量验证（`scripts/verify-pr-checks full` 及针对性单测）→ 平板标准 Mock 真机深浅色与照片背景截图取证 → 用户确认后推送 `feature/shot-curve-print` 并通过 `./scripts/create-pr` 创建 PR 合入 `develop`。
- 验证证据：本地运行 `EscPosThermalEncoderTest`、`ShotPrintReceiptTest`、本地化校验、Lint 与 APK 编译校验；在已连接平板（`io.openhoyi.mobile.mock`）验证历史预览入口、萃取详情入口、80mm/58mm 票面切换、门店署名、深浅色与照片背景留白可读性及导出样张。
- 协议与设备风险：完全不触碰咖啡机与蓝牙电子秤的 BLE GATT 协议、连接门禁、写入队列、停机逻辑或未知记录恢复规则。热敏打印仅在用户主动点击「蓝牙热敏打印」时通过一次性经典蓝牙 RFCOMM（SPP UUID `00001101-0000-1000-8000-00805F9B34FB`）短连接发送 ESC/POS 光栅流，发送失败如实提示，不将未完成的套接字写入视为出纸成功。
- 发布：不发版、不修改正式版本号或签名；平板本地验证沿用已装标准 Mock 的 `versionCode`。
- 回退：通过标准 revert PR 回退新增打印页面与入口；不改变历史记录、冲煮日志或曲线持久化数据结构，无需卸载或清除数据。
- 未完成与阻塞：无物理 ESC/POS 热敏小票机连接本机时，蓝牙热敏通道完成字节级协议单测与配对引导验证，物理出纸留待门店热敏机实测确认。
