# 点击配方槽位未立即开萃时清空上一杯残留曲线

- **范围与验收：** 一杯萃取结束后，在萃取页 Dock（或从首页配方槽位 /「上一杯」）点击任意配方槽位时，若未立即启动新一杯萃取（如工作室模式温度不够进入预热/降温，或关闭「一键萃取」仅选配方），萃取页立即清空上一杯的残留实测曲线、旧标题与旧时长，展示所选配方的干净待机/预热准备页；若满足条件直接开萃则正常展示新一杯实时曲线。留在刚结束页不点槽位时仍可查看刚结束的一杯；服务端留存采样与历史记录不变。
- **基线与分支：** 从 `origin/develop`（`777f1add`）建立 `fix/slot-clear-retained-cup`，PR 目标 `develop`，遵守 [Git 工作流](../git-workflow.md)。
- **实现方案：** 在 `MainActivity` 统一将 `ExtractionLibraryPreview` 接通到 `selectLiveShortcutRecipe`（萃取页 Dock 槽位）、`ShortcutEntry.Home`（首页配方槽位与「上一杯」）以及同配方预热中的补点分支；保持普通「返回萃取页」入口与手动萃取自动跳转不变。
- **协议与设备风险：** 仅改变萃取页显示层的留存曲线可见性（复用既有 `ExtractionLibraryPreview`），不修改 BLE 协议、预热/开杯门禁、停止、重试、历史记录或设备未确认记录；不操作真实咖啡机。
- **集成与回退：** 本地通过单元测试、API 33 主机 Mock 场景及 `./scripts/create-pr` 全量检查后创建 PR，等必需 CI 通过后合并。如需回退，提交 revert PR 恢复 `MainActivity` 选槽预览绑定即可，不降级 APK、不清数据。

## 验证记录

- 单测与主机 Mock：API 33 原生渲染与单测 19/19 通过（`ExtractionLibraryPreviewTest`、`PendingRecipePresentationTest`、`ShortcutStartDispatchTest` 及全链路场景检查）。实测验证：一杯结束后曲线正常留存；工作室模式低温点萃取页 Dock 槽位后，图表立即清空上一杯残留曲线、标题切至新选配方 `待机 | —`、开始按钮显示 `预热中` 进度条，预热达温后仍保持干净准备页；随后达温一键开萃正常绘制新杯曲线；从首页配方槽低温进入萃取页同样展示干净准备页；服务端原杯采样与历史记录完整保留。
- 平板标准 Mock 覆盖核验：已按同签名、同 `versionCode=170` 覆盖安装到平板 `192.168.31.201:5555`，设备已装包与本地 APK SHA-256 一致（`1d0629ed07b23a0c9b878bb1beacfe7f459a7f71fffd44eb6802fb7b1683991a`）；未清除设备未知记录，未操作真实咖啡机。

