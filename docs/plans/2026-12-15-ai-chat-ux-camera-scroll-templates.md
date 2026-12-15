# HOYI.AI 拍照附件、进页展示最新内容与滑动询问模板

- 需求与范围：
  1. HOYI.AI 底部 `+` 附件菜单新增「拍照」（与「选择图片」「选择文件」并列），调用系统相机拍图后走现有去 EXIF/压缩/私密存储管线并立即清理缓存原图。
  2. 重新进入 HOYI.AI 页且存在历史消息或未完成对话时，自动滚动至底部最新内容（兼容系统栏 insets 二次布局，用户手动滚动后不再抢滚）；横竖屏旋转保持原阅读位置。
  3. 在消息输入框上方增加可左右滑动的胶囊式询问模板（覆盖 HOYI.AI 现有 7 项核心能力），非回复中常驻显示、软键盘弹出时自动收起；空框点击直接填入并定位光标，框内已有其他文字时弹窗确认后再覆盖。
- 来源分支/基线提交：`develop` (`b0d912d8`)。
- 工作分支：`feature/ai-camera-capture`（工作树 `/Users/boolean93/workspace/hoyi_app/openhoyi-ai-camera`）。
- PR目标：`develop`。
- 改动文件与步骤：
  - `mobile/src/main/AndroidManifest.xml`、`mobile/src/main/res/xml/ai_camera_paths.xml`、`scripts/test_ai_credential_policy.py`：注册受限 `AiCameraFileProvider`（仅 `cache-path` `ai_camera/`）及 `IMAGE_CAPTURE` 查询声明，并更新静态安全合约测试。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/AiAttachmentCameraCapture.kt`：相机门禁策略、UUID 文件名校验、临时文件清理、URI 授权与撤销。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/AiPromptTemplates.kt`：7 个中英双语模板定义、空/覆盖判断与光标定位策略。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/AiChatPolicy.kt`：新增 `AiChatScrollPolicy`（进页滚底判定与底部 scrollY 计算）。
  - `mobile/src/main/kotlin/io/openhoyi/mobile/AiChatPresentation.kt`、`mobile/src/main/kotlin/io/openhoyi/mobile/AiChatActivity.kt`：接入 3 项附件菜单与系统相机拍照、`CAMERA` 权限申请与常驻提示、进页自动展示最新内容、输入框上方胶囊模板栏与覆盖确认弹窗。
  - `mobile/src/main/res/values/ai_chat.xml`、`mobile/src/main/res/values-en/ai_chat.xml`：补充中英双语资源。
  - `mobile/src/test/kotlin/io/openhoyi/mobile/AiChatUxImprovementsTest.kt`、`mobile/src/androidTest/kotlin/io/openhoyi/mobile/PageBackgroundAiChecks.kt`、`mobile/src/androidTest/kotlin/io/openhoyi/mobile/AiAndroidUiChecks.kt`：补充 JVM 单测并同步受影响的 androidTest 断言。
- 推送与合并：检查工作树 → 本地验证（`./scripts/create-pr --check-only` / 完整 `verify`）→ 推送 `feature/ai-camera-capture` → 创建 PR 到 `develop` → 等待 `branch-policy` 与 `verify` 通过后按授权合入并跟进 prerelease。
- 验证证据：本地运行单元测试、静态策略测试、双语资源校验、Debug/Mock 构建与 lint，以及平板真机 Mock 验证截图（如用户授权/设备空闲）。
- 协议与设备风险：无咖啡机/电子秤蓝牙协议、写入队列或萃取控制改动；拍照仅通过受限 `cache/ai_camera/` 临时文件传递给系统相机，回调后立即撤销 URI 权限并删除临时原图，不触及密钥或云备份边界。
- 发布：不发版（仅合入 `develop` 链路，按既定规则跟进）。
- 回退：直接 revert 本次 PR；不改变现有会话存储格式或附件加密/私密存储格式，无数据迁移风险。
- 未完成与阻塞：实现与本地验证待执行。
