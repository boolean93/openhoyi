# 设置「关于」新增微信交流群与赞助二维码

- 需求与范围：
  1. 在 App「设置 → 维护 → 关于」区块紧贴应用更新卡片下方新增「交流与赞助」双卡片，分别展示 OpenHOYI 微信交流群二维码与微信赞赏收款码。
  2. 两张二维码直接复用 GitHub Pages 部署的同一静态图片（`assets/community/wechat-group.png` 与 `assets/sponsor/wechat-pay.png`，不向 `mobile/` 复制重复 PNG），优先走加速域名 `https://openhoyi.ios.dog/boolean93.github.io/openhoyi/...`，失败自动回退 `https://boolean93.github.io/openhoyi/...`，结合本地磁盘缓存与 ETag/Last-Modified 条件校验实现秒开与无感更新，支持手动强制刷新、点击大图预览、一键保存到相册（`Pictures/OpenHOYI`）及官网兜底入口。
  3. 同步在官网下载区（`site/index.html` `#download`）新增「加入微信交流群 ↓」锚点链接直达 `#support`，App 更新弹窗（`ReleaseUpdatePrompt`）保持精简不变。
- 来源分支/基线提交：develop + `d612ffac`
- 工作分支：`feature/about-community-sponsor`
- PR 目标：`develop`
- 改动文件与步骤：
  1. `mobile/src/main/kotlin/io/openhoyi/mobile/PagesQrAssetLoader.kt`：实现 Pages 二维码在线拉取、加速源优先回退、图片魔数与大小校验、原子磁盘缓存与 ETag/Last-Modified 条件请求。
  2. `mobile/src/main/kotlin/io/openhoyi/mobile/AboutCommunitySponsorCard.kt`：实现设置「关于」双卡片（平板双列并排等高、手机自动堆叠、深浅色与照片壁纸材质适配、二维码清晰静区、大图预览 Dialog 与保存到相册）。
  3. `mobile/src/main/kotlin/io/openhoyi/mobile/SettingsDocumentLayout.kt` 与 `AppSettingsFragment.kt`：接入分类切换回调（仅在进入维护/关于分类时触发在线刷新）并将卡片挂载在 `about` 区块应用更新卡片下方。
  4. `mobile/src/main/res/values/advanced_settings.xml` 与 `values-en/advanced_settings.xml`：补充中英文文案。
  5. `mobile/src/test/kotlin/io/openhoyi/mobile/PagesQrAssetLoaderTest.kt`：覆盖加速源优先、回退 GitHub Pages、304 缓存命中、非法非图片响应保护、超限拒绝与强制刷新参数。
  6. `site/index.html` 与 `scripts/test_product_pages.py`：下载区增加「加入微信交流群 ↓」锚点及对应静态页测试。
- 推送与合并：检查工作树 → 本地验证 → `./scripts/create-pr` 创建 PR → `branch-policy`、`verify`、`Product Pages` 检查通过 → PR 合并。
- 验证证据：
  - `python3 -m unittest discover -s scripts -p test_product_pages.py -v`：22/22 通过。
  - `python3 -m unittest discover -s scripts -p test_git_policy.py -v`：9/9 通过。
  - `./gradlew :mobile:testMockUnitTest --tests io.openhoyi.mobile.PagesQrAssetLoaderTest --tests io.openhoyi.mobile.ResourceMessageTest --no-daemon --console=plain`：全部通过。
  - `./gradlew :mobile:assembleMock --no-daemon --console=plain -PhoyiVersionCode=170 -PhoyiVersionName=0.2.0-local.170`：编译打包通过。
  - 平板实机验收（`M2105K81AC`, `2560x1600`, 标准 Mock 包 `io.openhoyi.mobile.mock`）：已验证从 Pages 实时拉取缓存（`wechat-group.img` 209552B / `wechat-pay.img` 151461B）、点击放大预览、保存相册到 `Pictures/OpenHOYI/openhoyi-wechat-group.png`，以及深/浅色 × 纯色/照片壁纸 4 场景截图。
- 协议与设备风险：无影响。不涉及蓝牙协议、咖啡机控制、电子秤或历史数据存储。
- 发布：不发版。
- 回退：通过 revert PR 即可完整移除，不涉及任何持久化业务数据 schema 变更（缓存位于 `cacheDir/pages_qr_cache`）。
- 未完成与阻塞：无。
