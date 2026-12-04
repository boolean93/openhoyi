# 修复音频反馈集成测试中萃取自动进入曲线页后的页面断言

## 问题

- PR #235 落地“萃取期间自动进入并锁定在实时曲线页”后，在 `BrewAudioInstrumentation.verifyFeedbackService` 中通过 `service.startShot(...)` 启动萃取时，`MainActivity` 会自动切换到 `ExtractionFragment`，并在萃取结束后保持停留在 `ExtractionFragment` 展示反馈弹窗。
- 旧测试仍按启动前停留在首页的假设调用 `homePage().feedbackUi.isShowing`，在 `Verify Mock lifecycle` 的 `audio` 步骤抛出 `IllegalStateException: root:BREW is not the active rendered Fragment`。

## 方案

- 在 `BrewAudioInstrumentation.verifyFeedbackService` 中补充 `extractionPage()`，对萃取完成后的反馈展示、页面重建不重播、新一轮萃取自动关闭旧弹窗均断言 `extractionPage().feedbackUi`，并在 `recreate()` 后调用 `waitForIdleSync()`；萃取结束后切回首页验证跨页不重复弹出与重开开关不复活仍保留原有 `homePage()` 断言。

## 验收

- 本地编译 `:mobile:compileMockAndroidTestKotlin` 通过，`./scripts/create-pr` 前置检查与 PR 必需 CI 通过，合入 `develop` 后 `Verify Mock lifecycle` 全套通过。
