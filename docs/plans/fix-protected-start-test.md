# 修复受保护启动按钮的 Mock 生命周期断言

- 需求与范围：PR #245 把萃取页启动按钮改为圆角底色 drawable（四态配色），`DirectStartChecks.verifyProtectedStart` 仍按旧实现读取 `backgroundTintList`，导致 develop 上 `Verify Mock lifecycle` 失败并阻塞 Develop 测试版发布。仅更新测试断言，产品代码不变。lifecycle 后续阶段 `LanguageChartChecks` 另硬编码旧版实时压力曲线色，同样需要跟进新配色。
- 来源分支/基线提交：develop + 8d8d0eb945f9c95caf530f982ee345f026ef34e5。
- 工作分支：fix/protected-start-test。
- PR目标：develop。
- 改动文件与步骤：
  - `mobile/src/androidTest/kotlin/io/openhoyi/mobile/LanguageChartChecks.kt`：预期实时压力曲线色改为新配色（浅 `#1F6FD6`、深 `#6EA8FF`）。
  - `mobile/src/androidTest/kotlin/io/openhoyi/mobile/DirectStartChecks.kt`：保护态改为校验 RippleDrawable 内容层的 `liveProtectedFill` 底色，其余断言（可见、可点、提示文案、不派发启动）不变。
- 推送与合并：本地验证 → 普通推送 → 手动触发 Verify Mock lifecycle → PR（branch-policy、verify）→ 合并，合入后 develop push 四项检查通过即触发测试版发布。
- 验证证据：平板 Mock 上 `mainNavigationChecks` 通过（MAIN_NAVIGATION_CHECKS_PASSED、MAIN_EXTRACTION_NAV_LOCK_PASS）；CI 手动 lifecycle 结果见 PR 正文。
- 协议与设备风险：仅测试代码，无协议、队列、门禁或设备行为变化。
- 发布：不发版；合入后由 Develop 自动测试版通道承接。
- 回退：revert 该测试提交即可。
- 未完成与阻塞：无。

具体规则以 [Git工作流](../git-workflow.md) 为准。
