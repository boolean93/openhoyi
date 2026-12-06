# OpenHOYI Release APK 体积优化（R8 / ABI 过滤 / 音频压缩 / 冗余清理）

- 需求与范围：在不改变核心功能与视觉表现的前提下，落实线上 `release` APK 体积优化 4 项改动：
  1. `release` 仅保留 ARM 原生库（`arm64-v8a`、`armeabi-v7a`），剔除 `x86`/`x86_64`（`debug`/`mock` 保持全 ABI 不影响 CI x86_64 模拟器测试）。
  2. 将 `mobile/src/main/assets/brew-feedback/` 下 12 个未压缩语音 `.wav` 转码为 AAC-LC 64kbps mono 22050Hz `.m4a`（`-movflags +faststart`，`minSdk=26` 全版本原生支持且 AAPT2 默认 `STORED` 适配 `assets.openFd`），同步更新 `BrewFeedbackClips`、来源清单与单测。
  3. 通过 `packaging.resources.excludes` 清理 Android 无用的 `org/fusesource/jansi/**`、`META-INF/native-image/**`、`DebugProbesKt.bin`、`kotlin-tooling-metadata.json`、`META-INF/*.version`。
  4. 为 `release` 正式开启 R8（`isMinifyEnabled = true`、`isShrinkResources = true`、`proguard-android-optimize.txt` + `mobile/proguard-release.pro`），补齐 `apksig` `@Asn1Class`/`@Asn1Field` 反射保留规则（并同步至 `proguard-mock-optimize.pro`），在 `.github/workflows/develop-apk.yml` 将 `mapping.txt` 私有归档为独立构建产物（不随公开 Release 发布）。
- 来源分支/基线提交：`develop` @ `131464dc`（对应线上最新 `dev-220` 29.23 MiB 基线）
- 工作分支：`chore/apk-size-optimization`
- PR目标：`develop`
- 改动文件与步骤：
  - `mobile/src/main/assets/brew-feedback/en_*.wav` → `en_*.m4a`
  - `mobile/src/main/kotlin/io/openhoyi/mobile/BrewFeedbackClips.kt`
  - `mobile/src/test/kotlin/io/openhoyi/mobile/BrewFeedbackAudioTest.kt`
  - `docs/evidence/local-brew-audio-assets.json`
  - `mobile/proguard-release.pro`（新增）、`mobile/proguard-mock-optimize.pro`
  - `mobile/build.gradle.kts`
  - `.github/workflows/develop-apk.yml`
  - `docs/plans/apk-size-optimization.md`
- 推送与合并：检查工作树 → 运行完整本地检查与 `scripts/verify-pr-checks full`（含 disposable `assembleRelease` 验签与构建） → 推送工作分支 → 通过 `./scripts/create-pr` 创建 PR → 等待 `branch-policy` 与 `verify` 通过。
- 验证证据：
  - 隔离 `assembleRelease` 实测体积：**29.23 MiB (30,652,587 B) → 17.93 MiB (18,802,463 B)**，净减 **11.30 MiB（-38.7%）**；DEX 由 3 个（8.77 MiB）压为单 `classes.dex`（2.31 MiB，-73.6%）；`lib/` 由 6.34 MiB（4 ABI）降至 2.85 MiB（2 ARM ABI）；`assets/` 由 1.47 MiB 降至 0.31 MiB（12 个 `.m4a` 全部 `STORED`）；`mapping.txt` 正常产出且 `NOPServiceProvider`、`apksig` ASN.1 结构、`zxingcpp.BarcodeReader` 均精确保留。
  - 完整本地验证见 PR 正文记录的 `scripts/verify-pr-checks full` 与 `./scripts/create-pr` 输出。
- 协议与设备风险：不修改任何 BLE 协议、固件指令、本地存储 schema 或签名身份。R8 开启属于字节码级变更，存在未知反射路径误裁风险，需在合并后通过 `develop` 自动预发布包进行真机冒烟回归（AI 聊天、扫码、自动更新验签、萃取提示音播放）。
- 发布：本 PR 不直接发版；合入 `develop` 后由既有 `develop-apk.yml` 按门禁自动构建预发布包并私有归档 `mapping.txt`。
- 回退：直接 revert 本 PR 即可恢复原无 R8、4 ABI、WAV 音频打包状态；不影响已有用户数据、包名或签名升级链。
- 未完成与阻塞：本次在本地未连接真机执行优化后 `release` APK 的运行时实机冒烟（AI/扫码/更新验签/M4A 播放），合并后由 `mock-lifecycle` AVD 验证 M4A 真机解码并由用户/真机核验 R8 release 包。

具体规则以 [Git工作流](../git-workflow.md) 为准。
