# OpenHOYI 产品官网（GitHub Pages）Liquid Glass 视觉与内容升级规划

- 遵守规则：[Git 分支、推送与发布规则](../git-workflow.md)
- 目标分支：`develop`（工作分支 `feature/pages-liquid-glass`）

## 背景与目标

现有 `site/index.html`、`site/styles.css` 与 `site/import-official-curves.html` 的视觉和文案停留在早期基线（灰绿背景光斑、伪序号 `01 / 能力` 与过时功能描述），未能反映 `develop` 截至近期已实装的核心体验与独有能力。

本次升级在不改动任何业务功能、`product.js` 安全契约、离线零外链要求与截图溯源的前提下：

1. **视觉体系升级（Apple Liquid Glass 双层材质）**：内容层采用冷瓷灰 `#F5F6F8` 与纯白 `#FFFFFF` 实底，阳极深炭黑 `#0E1116` 排版与原生钴蓝 `#176BD1` 单一主交互色；仅在悬浮顶栏、Hero 实时萃取浮卡、双杯对照分段器与大图查看器顶栏使用折射玻璃，并完整提供 `prefers-reduced-transparency`、`prefers-contrast: more`、`prefers-reduced-motion` 与 `forced-colors` 无障碍回退。
2. **文案与内容更新**：去掉啰嗦的说明文墙、AI 套话及面向内部开发的「待实机验证」标签，全面更新为当前已实装的重点能力（自动手冲与 10 步多曲线编排 / 粕谷哲十段萃预设、A1 黑白二维码分享卡与离线导入、蓝牙热敏小票打印出杯曲线、4 套主题与自定义壁纸半透明适配、清瓷表盘直调温、HOYI.AI 咖啡师复盘、5 品牌电子秤与逐日休眠计划、应用内测速直更）。
3. **次级页与测试同步**：同步 `site/import-official-curves.html` 与 `site/import-guide.css` 至同套视觉 Token，更新 `scripts/test_product_pages.py` 中与旧文案绑定的断言，保留全部结构、无障碍、安全、图片哈希、下载契约及 `site/curve/` 编解码校验。

## 改动范围

- `site/index.html`
- `site/styles.css`
- `site/import-official-curves.html`
- `site/import-guide.css`
- `scripts/test_product_pages.py`
- `docs/plans/2026-12-05-pages-liquid-glass.md`

## 验收与部署

1. 本地运行 `./scripts/create-pr --check-only` 与 `python3 -m unittest discover -s scripts -p 'test_product_pages.py' -v`、`test_release_update_index.py`、`test_curve_import_prompt.py` 全部通过；
2. Playwright 验证桌面（`1440×900`）与手机（`390×844`）零横向溢出、零脚本报错，且四通道曲线切换与原图 `<dialog>` 交互正常；
3. 通过 PR 合入 `develop` 后跟进 `Product Pages` 工作流完成线上自动构建与 `verify-public` 发布确认。
