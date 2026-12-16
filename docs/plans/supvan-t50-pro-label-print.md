# 硕方（SUPVAN）T50 Pro 标签打印功能规划与实机验证清单

遵循 [Git 工作流](../git-workflow.md) 与 [任务规划模板](task-template.md)。

- **需求与范围**：基于路线 A（纯 Kotlin 自研开源协议，零厂商闭源 `.jar`/`.so`）完成 OpenHOYI 硕方 T50 Pro 标签打印（Phase 1 + Phase 2）：新增纯 JVM 模块 `:label-printer-core`、`bluetooth-android` 双模传输与扫描器、`mobile` 离屏 203 DPI 混合二值化渲染、3 套咖啡业务模板 + 203 DPI 对齐测试签、`LabelPrintActivity` 1-bit 所见即所得工作台、5 处业务入口与设置页设备卡片、以及 `mock` 专用虚拟标签机。
- **来源分支 / 基线提交**：`origin/develop`（`3dbb8df2`）
- **工作分支**：`feature/supvan-t50-label-print`
- **PR 目标**：`develop`
- **改动文件与步骤**：
  1. `:label-printer-core`：`MonoBitmap`（列优先 LSB-first 打包 + 384 dots 打印头居中/对称裁剪）、`DitherEngine`（硬阈值 + 蛇形 Floyd-Steinberg 混合二值化）、`LzmaEncoder`（`org.tukaani:xz:1.10`，8 KiB 字典、13B Header、无 EOPM）、`Supvan7E5ACodec`、`SupvanMediaCatalog`、`SupvanT50Protocol`。
  2. `:bluetooth-android`：`BleLabelPrinterTransport`、`RfcommLabelPrinterTransport`、`DualModeTransportSelector`、`PrinterDiscoveryScanner`，以及 `ScanCoordinator` 轻量 `Owner.PRINTER` 互斥租约。
  3. `:mobile`：`LabelPrintManager`（懒加载、45s 空闲断连、退页/切后台立即断连）、`LabelPrinterPreferences`、`LabelRenderer`、`LabelTemplates`、`LabelPreviewView`、`LabelPrintActivity`、`LabelPrinterSettingsCard`、双语 `values/label_printer.xml` & `values-en/label_printer.xml`、`mock` 变体 `MockLabelPrinterSupport`，接入 `BeanInventoryFragment`、`BeanBatchActivity`、`HistoryDetailContent` / `ShotPrintActivity`、`BrewReviewActivity`、`AppSettingsFragment`。
- **推送与合并**：检查工作树 → 运行 `./scripts/create-pr` 本地全量检查（含 `full` 与 `release-config`）→ 普通推送 `feature/supvan-t50-label-print` → 创建目标 `develop` 的 PR → 等待 `branch-policy` 与 `verify` 必需检查通过。
- **验证证据**：PR 正文与评论记录本地全量单测、本地化校验、Android Lint、Debug/Mock/Release R8 预检以及 GitHub Actions `verify` 结果。
- **协议与设备风险**：
  - 咖啡机与电子秤链路：零改动 `NativeDeviceHub`、`DeviceRole`、`DeviceAutoConnectOwner` 与 `MobileService` 前台保活；萃取未收敛（`DeviceConnectionGate.unsettled`）时阻止标签机扫描与建连；BLE 扫描通过 `ScanCoordinator.Owner.PRINTER` 租约暂停自动电子秤扫描，且绝不调用 Classic BT `startDiscovery()`。
  - 标签机协议：指令码、帧头 `7E 5A`、512B `AA BB` 数据帧、4096B `PAGE_REG_BITS` 打印缓冲与 stride-256 校验、8 KiB 无 EOPM LZMA 流、状态位、电池电压与 `0x5D` 无芯片合成 RFID 均已交叉核对 `heeen/supvan-cups`、`khromov/supvan-katasymbol-printer-web-ui`、`louisalexander/labelibre`；国行实机微调参数集中于 `SupvanHardwareTuning`。
- **发布**：不发版；不打发布标签，不修改包名、签名或版本号。
- **回退**：常规代码 revert PR 即可；偏好保存在独立 `label_printer_preferences`，不影响咖啡机/电子秤/豆库/萃取历史数据或未知设备记录。
- **未完成与阻塞**：真机硬件打印尚未在物理国行 T50 Pro 上实测（主人不在家，CI 绿色不等于硬件验收），见下方首次实机核对清单。

## 国行硕方 T50 Pro 首次真机实测清单

1. **绑定与通道确认**：打开 **设置 → 设备 → 标签打印机 → 连接 / 切换标签机**，确认列表识别到 T50 Pro（如 `T0xxxx` 广播名）并成功连接；查看诊断日志中的 `printer.ble.profile` 或 `printer.rfcomm.connected` 确认主通道。
2. **203 DPI 方向与居中核验**：点击 **打印自检测试签**，核对纸面：
   - 左上角 `L` 方向标与 `OpenHOYI · T50 Pro` 文字应正向不镜像（若水平镜像，将 `SupvanHardwareTuning.mirrorAcrossHead` 改为 `false`）；
   - 四周边框在 40×30mm / 50×30mm 纸面上居中不偏印；
   - 10 mm 刻度标尺与 1-dot / 2-dot 分辨率条清晰无断裂。
3. **RFID 与无芯片普通热敏纸核验**：
   - 装入原厂 RFID 卷时，工作台状态胶囊应显示 `RFID 宽×高mm` 与剩余张数；
   - 装入无芯片普通热敏纸时，提示切换「通用热敏纸模式」，按手动选择尺寸正常出纸且不报红错。
4. **3 套业务模板与扫码闭环**：
   - 豆库 → 豆罐养豆卡（核对 `D+N` 养豆天数、风味与配方 QR 可用 `CurveQrScannerActivity` 扫回）；
   - 历史 → 萃取曲线迷你小票（核对 4 线型清晰度）与 AI 评杯贴（含复盘页「保存并打印杯贴」）。
5. **咖啡机 + 电子秤共存核验**：
   - 连接咖啡机与电子秤，萃取过程中打开标签工作台确认蓝牙扫描/打印被温和拦截（预览与保存 PNG 正常），`WireTrace` 零断连；
   - 非萃取态完成打印后等待 45 秒（或直接退出工作台），确认诊断日志记录 `printer.disconnect` 自动释放 GATT。
