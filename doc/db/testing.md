# 双数据库集成验证

从仓库根目录执行，使用 JDK 17、Maven 3.9 和可运行 Linux 容器的 Docker。首次运行需要拉取 Testcontainers 资源回收镜像和所选的数据库镜像。不要指定业务数据库连接；测试只连接自己启动的随机端口，结束后销毁容器。

```sh
mvn clean package
mvn clean verify -Pdb-integration-test
mvn clean verify -Pdb-integration-test -Ddb=mysql
mvn clean verify -Pdb-integration-test -Ddb=postgresql
mvn clean verify -Pdb-integration-test -Ddb=mysql -Ddb.version=8.4
```

第一条命令不启动 Docker。其余命令依次验证全部三个环境、MySQL 8.0 和 8.4、PostgreSQL 18、仅 MySQL 8.4。PowerShell 下可将含点号的参数写成 `'-Ddb.version=8.4'`。只复现一组测试时追加 `-Dit.test=RegistryReportIT` 等；这不能替代完整验收。数据库 Profile 不执行发布签名和历史手工测试。

## 验收依据

- `SchemaIT` 使用 `doc/db` 正式脚本，覆盖默认及自定义 Schema、重复初始化和 3.5.0 存量基线。历史脚本来自 3.5.0，不要用当前全量脚本覆盖它。
- `StartupIT` 验证驱动、版本、错误诊断、权限及错误目标。`CrudIT` 验证业务筛选、生成键、身份匹配、回调和清理。
- `RegistryReportIT` 验证并发心跳、续约、自然日边界和日报覆盖。`ScheduleIT` 验证双事务竞争、批次失败、断连、恢复、任务生命周期及告警处理权。
- 在 `xxl-job-admin/target/failsafe-reports/TEST-*.xml` 核对用例及失败详情；日志中的 `Database verification:` 给出实际版本。每个 CI 作业独立归档。容器不可用、筛选条件无效或无用例时排查 Docker 和 Maven 配置，不能通过跳过测试放行。

合并和发布要求见 [CI 规则](../../.github/workflows/README.md)。真实执行器网络和持久化重启另按 [Compose 指南](../../docker/README.md) 验证；百万日志性能评估不随本套测试执行。

## 本地验收记录（2026-12-28）

在 Windows、JDK 17、Docker Desktop Linux 容器上执行。一次性测试库使用 tmpfs，结束后由 Testcontainers 回收。

- `mvn clean package` 成功，不启动数据库容器。`xxl-job-admin-3.5.0.jar` 同时包含 `mysql-connector-j-26.7.0` 和 `postgresql-42.7.13`。
- `-Ddb=mysql`：MySQL 8.0.46、8.4.13，11 个用例，失败、错误、跳过均为 0。
- `-Ddb=postgresql`：PostgreSQL 18.7，6 个用例，失败、错误、跳过均为 0。
- 全矩阵：上述三个版本，16 个用例，失败、错误、跳过均为 0。报告覆盖 `SchemaIT`、`StartupIT`、`CrudIT`、`RegistryReportIT`、`ScheduleIT`。
- `-Ddb=invalid`、`-Dit.test=NoSuchIT`、以及临时改用不存在的测试镜像时，构建均非零退出；错误分别为不支持的数据库、没有匹配用例、镜像拉取失败。未改用 `application.properties` 中的业务库。本机 Testcontainers 固定使用 Docker 命名管道，未通过停止 Docker 来模拟引擎不可用。

GitHub 分支规则和发布门槛仍需维护者按 CI 说明配置并在远端验证。
