# 根治 Product Pages 产物可见性竞态

- 基线 `develop` `d0a178d0`（#220）；工作分支 `fix/pages-artifact-race`，PR 目标 `develop`，遵守 [Git 工作流](../git-workflow.md)。
- 根因：`Product Pages`（runs `47068414439`、`47070825255`）在同一 job 中完成 `upload-pages-artifact` 后约 0.39 秒即调用 `deploy-pages`，后者对 `ArtifactService/ListArtifacts` 仅查询一次且无重试，遇 GitHub 产物索引延迟直接报 `Found 0 artifact(s)`，导致 `updates/dev.json` 停留在旧版 `dev-212`。
- 改动范围：
  - `scripts/release_update_index.py`：新增 `wait_for_artifact` 与 `wait-artifact` 子命令，经只读 Actions API 确认本 run 上传的 `github-pages` 产物（按精确 `artifact_id` 且未过期）已可见后再继续部署；遇 5xx 退避重试，4xx/重复产物立即失败。
  - `.github/workflows/product-pages.yml`：升级 Pages 官方 action 至 Node 24 版本（`configure-pages@v6`、`upload-pages-artifact@v5`、`deploy-pages@v5`）；仅为 `deploy` job 增加只读 `actions: read`；在 `upload-pages-artifact` 与 `deploy-pages` 之间增加 `wait-artifact`（默认先等待 5s 稳定并轮询确认产物元数据可见），不使用 `continue-on-error`，保留最终 `verify-public` 逐字节回读校验。
  - `scripts/test_release_update_index.py`：补齐 `wait_for_artifact` 与工作流静态安全约束单测。
- 风险边界：仅改 Pages 部署脚本与工作流，不改应用代码、BLE 协议、设备控制、APK 签名或发布账本；`validate` job 保持无写权限、无 `actions: read`。
- 验证与回退：本地运行更新索引、站点与工作流单测以及 `./scripts/create-pr` 门禁；合入 `develop` 后由 `Product Pages` 真实部署并确认线上 `updates/dev.json` 更新至 `dev-214`。回退走 revert PR，不影响已发布 APK 与设备数据。
