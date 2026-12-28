# 数据库合并与发布门槛 / Database checks for merges and releases

必需检查 / Required check: **`Database integration gate`**（[Java CI](maven.yml)，job ID `database-gate`）。

在 JDK 17 上并行执行 MySQL 8.0、MySQL 8.4 和 PostgreSQL 18 集成测试。检查各作业日志中的实际数据库补丁版本及对应 `db-mysql-8.0`、`db-mysql-8.4`、`db-postgresql-18` 报告。矩阵不成功、环境缺失、空报告、失败、错误或跳过用例均会阻止后续打包。性能测试不在此门槛内。参见[本地复现](../../doc/db/testing.md)。

**维护者须单独配置**，提交工作流不会自动开启分支或发布保护：

1. 先在目标分支运行一次 Java CI。在仓库 Settings → Rules → Rulesets 新建或更新启用的 Branch ruleset，覆盖默认分支、`3.5.0-pg` 和实际接收变更的维护、发布分支。
2. 要求通过 PR 合并，启用 Require status checks to pass，选择 GitHub Actions 提供的 `Database integration gate`，要求合并前分支为最新状态或使用合并队列。限制绕过权限，避免其他工作流使用同名检查。不要仅要求 `build`：上游失败时它会被跳过。
3. 发布前验证同一提交。此仓库的 Java CI 只打包，不发布。独立的发布工作流须以 `uses: ./.github/workflows/maven.yml` 调用本工作流（例如 job `verify`），并令发布 job `needs: verify`，仅在成功时运行；不要使用 `always()` 或 `continue-on-error` 绕过。限制发布标签创建及发布凭据到受控流程。标签推送触发验证，不能阻止已发生的打标签或手工发布。
4. 在测试分支和无发布权限的演练流程中，分别模拟单环境失败、移除一个矩阵项、跳过一个用例、零用例及报告缺失，确认汇总失败、PR 不能合并、发布步骤未执行。恢复后核对三个报告、必需检查及待发布 SHA 一致，再放行。

**Maintainer setup:** workflow files alone do not protect branches or releases.

1. Run Java CI once. In Settings → Rules → Rulesets, activate a branch ruleset for the default branch, `3.5.0-pg` and every maintenance or release target.
2. Require pull requests and the GitHub Actions status check `Database integration gate`. Require an up-to-date branch or use the merge queue. Restrict bypasses and keep the check name unique. Requiring only `build` is insufficient because it can be skipped.
3. Java CI packages but does not publish. For the exact release commit, call `uses: ./.github/workflows/maven.yml` from a verification job (e.g. `verify`) and make publication depend on its success with `needs: verify`. Do not override failures. Restrict release tags and credentials to controlled automation. Tag push checks cannot prevent manual publication or undo tag creation.
4. In a test PR and a dry run without publishing credentials, fail one environment, remove a matrix entry, skip a test, run zero tests or omit a report. Each should block the merge and prevent publication. Restore the matrix and verify the tested SHA, actual database versions in the logs and all three Failsafe artifacts. Performance tests run separately.
