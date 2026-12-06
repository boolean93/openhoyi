# 曲线二维码分享卡片与 Pages 落地页导入规划

- 需求与范围：为单条自定义配方曲线新增「浅瓷配方分享卡片图（含二维码）+ 紧凑 Pages 分享链接」分享方式，以及「应用内相机扫码（CameraX + zxing-cpp）+ 相册选图识码 + 粘贴链接/旧 JSON + `openhoyi://curve` 深链」导入路径，并在 `site/curve/` 提供离线解码预览与自然引流落地页。不改动历史 ZIP 导出与蓝牙协议。
- 来源分支/基线提交：`develop` / `585eae99`
- 工作分支：`feature/curve-qr-share`
- PR目标：`develop`
- 改动文件与步骤：
  1. `mobile/src/main/kotlin/io/openhoyi/mobile/CurveShareCodec.kt` 及单测：实现无损紧凑二进制编码（含 CRC-16）、`https://boolean93.github.io/openhoyi/curve/#<payload>` 与 `openhoyi://curve#<payload>` 解析，向后兼容原始 JSON。
  2. `mobile/build.gradle.kts`、`mobile/src/main/AndroidManifest.xml`、`mobile/src/main/res/xml/update_paths.xml`：接入 `io.nayuki:qrcodegen:1.8.0`、`io.github.zxing-cpp:android:3.2.0` 与 CameraX 1.4.2；新增可选相机权限（`camera required="false"`）、扫码页声明、`openhoyi://curve` 深链与共享卡片缓存路径。
  3. `mobile/src/main/kotlin/io/openhoyi/mobile/CurveShareCardRenderer.kt` 与 `CurveShareActivity.kt`：绘制 1080px 浅瓷配方卡片 PNG（名称、模式、核心指标、阶段曲线图、阶段明细与二维码），升级分享页主操作为「分享卡片图」「复制分享链接」，保留 JSON 文件导出兜底。
  4. `mobile/src/main/kotlin/io/openhoyi/mobile/CurveQrScannerActivity.kt`、`CurveQrDecoder.kt`、`CurveImportActivity.kt`：新增应用内扫码页、相册选图识码、粘贴链接/JSON 自动识别及 `openhoyi://curve` 深链进入既有 `CurveImportPreviewActivity`。
  5. `site/curve/index.html`、`site/curve/curve.css`、`site/curve/curve.js` 及 `scripts/test_product_pages.py`：实现与移动端字节级一致的离线解析落地页，按微信/系统浏览器自适应单主按钮，底部展示 OpenHOYI 介绍与 APK 下载入口。
  6. 同步 `mobile/src/main/res/values/strings.xml`、`localization/catalog/source.json`、`localization/catalog/en.json` 并生成英文资源。
- 推送与合并：检查工作树 → 本地运行 `./scripts/create-pr --check-only` → 推送 `feature/curve-qr-share` → 通过 `./scripts/create-pr` 创建 PR 指向 `develop` → 等待 `branch-policy`、`verify` 通过。
- 验证证据：JVM 单测（编解码、边界/损坏输入、跨端一致性、QR 矩阵、卡片渲染逻辑）、Python 站点与本地化校验、Gradle 编译与 `lintDebug`、APK 资源检查；设备实测扫码/卡片视觉待真机或平板验证并记录实际结果。
- 协议与设备风险：仅影响配方分享/导入界面与静态网页，不修改蓝牙协议、机器写入帧、队列门禁或历史记录存储。所有导入曲线继续经过 `CustomCurveDocument.validate()` 与 `CurveImportPreviewActivity` 人工确认，不自动写入或启动机器。
- 发布：不发版，不修改版本号、签名或发布标签。
- 回退：通过常规 PR revert 回退；保留原 JSON 分享与导入兼容，不影响既有本地配方数据。
- 未完成与阻塞：无。

具体规则以 [Git工作流](../git-workflow.md) 为准。
