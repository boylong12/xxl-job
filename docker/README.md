# Docker Compose：MySQL 或 PostgreSQL / MySQL or PostgreSQL

仅供本地演示。使用 JDK 17、Maven 和 Docker Compose v2+。两套示例都包含数据库、`xuxueli/xxl-job-admin:local` 和 Spring Boot 示例执行器。默认使用相同的宿主机端口（8080、9999），一次只启动一套。先在仓库根目录执行：

For local demos only. Use JDK 17, Maven and Docker Compose v2+. Both stacks include a database, the same `xuxueli/xxl-job-admin:local` image and the sample Spring Boot executor. Run one at a time because they share host ports 8080 and 9999 by default. Start at the repository root:

```sh
mvn clean package
cd docker
```

## MySQL 8.4（默认 / default）

保留现有 `.env` 入口和 `MYSQL_PATH`。新建环境设置 `MYSQL_ROOT_PASSWORD`、`MYSQL_PATH`（持久化目录）、`XXL_JOB_ADMIN_PORT` 和 `XXL_JOB_ADMIN_CONTEXT_PATH`。不要提交真实口令；可用外部环境变量覆盖。示例使用 root，生产环境使用受限账号。只有空的 `MYSQL_PATH/data` 才执行 [MySQL 全量脚本](../doc/db/tables_xxl_job.sql)。

Keep the existing `.env` entry point and `MYSQL_PATH`. For a new installation set `MYSQL_ROOT_PASSWORD`, `MYSQL_PATH` (persistent directory), `XXL_JOB_ADMIN_PORT` and `XXL_JOB_ADMIN_CONTEXT_PATH`. Override values via the environment; never commit passwords. This demo uses root; use a restricted account in production. Only an empty `MYSQL_PATH/data` triggers the [MySQL script](../doc/db/tables_xxl_job.sql).

```sh
docker compose config --quiet
docker compose up -d --build
docker compose ps
# Stop after verification / 验证后停止
docker compose down
```

已有 3.5.0 MySQL 部署：先备份并验证数据库和配置可恢复，保留旧镜像。维护窗口内停止旧 Admin，保留原数据库容器、目录和连接参数，仅用 `docker compose up -d --no-deps --build xxl-job-admin` 替换 Admin。不要执行全量或增量 SQL。回退时停止新版，恢复旧镜像及配置。

For an existing 3.5.0 MySQL deployment, back up the database and configuration, verify recovery and retain the old image. Stop the old Admin during maintenance. Keep the running database, data directory and connection settings; replace only Admin with `docker compose up -d --no-deps --build xxl-job-admin`. No SQL is needed. To roll back, stop the new Admin and restore the old image and configuration.

## PostgreSQL 18

首次使用时将 [配置模板](.env.postgresql.example) 复制到仓库外，例如 `$HOME/xxl-job-pg.env`，限制文件读取权限。分别设置 `POSTGRES_PASSWORD`（初始化管理员）和 `XXL_JOB_DB_PASSWORD`（Admin 运行账号），不要使用相同的值。无需修改 MySQL 的 `.env`。以下命令均在 `docker/` 中执行：

Copy the [template](.env.postgresql.example) outside the repository once, e.g. to `$HOME/xxl-job-pg.env`. Restrict read access and set distinct values for `POSTGRES_PASSWORD` (bootstrap administrator) and `XXL_JOB_DB_PASSWORD` (Admin runtime account). Leave the MySQL `.env` unchanged. Run in `docker/`:

```sh
docker compose --env-file "$HOME/xxl-job-pg.env" -f docker-compose-postgresql.yml config --quiet
docker compose --env-file "$HOME/xxl-job-pg.env" -f docker-compose-postgresql.yml up -d --build
docker compose --env-file "$HOME/xxl-job-pg.env" -f docker-compose-postgresql.yml ps
# Stop after verification / 验证后停止
docker compose --env-file "$HOME/xxl-job-pg.env" -f docker-compose-postgresql.yml down
```

`postgres:18-alpine` 独立卷 `postgresql-data` 挂载到 `/var/lib/postgresql`。首次引导依次执行[建表脚本](../doc/db/tables_xxl_job_postgresql.sql)和[授权脚本](postgresql-grants.sql)，在 `xxl_job.public` 初始化，Admin 用 `xxl_job_app` 连接，仅有连接、Schema 使用、表读写和序列使用权限。改环境变量不会更新已有角色口令。初始化中断时保留卷，由 DBA 修复或从备份恢复，不要在已有数据上重跑全量脚本。MySQL 专用旧版不能用于 PostgreSQL 回退。

`postgres:18-alpine` mounts the separate `postgresql-data` volume at `/var/lib/postgresql`. First boot runs the [schema](../doc/db/tables_xxl_job_postgresql.sql) then the [grants](postgresql-grants.sql) in `xxl_job.public`. Admin connects as `xxl_job_app` with connection, schema usage, table read/write and sequence usage privileges. Editing environment variables does not rotate existing passwords. After a failed initialization, keep the volume for DBA repair or restore a backup. Do not rerun full scripts on existing data or roll PostgreSQL back to a MySQL-only application.

## 启动与重启验收 / Startup and restart checks

1. Admin 等待数据库 TCP 就绪。核对启动日志中的数据库版本、目标和时区，确保集群使用同一可写主库，JVM、JDBC 及数据库会话时区一致（示例为 `Asia/Shanghai`）。不要分享包含口令的完整 `compose config` 输出。
2. 访问配置的 Admin 地址（默认 `http://localhost:8080/`），修改初始管理员密码。确认执行器在线，手动运行示例任务，记录任务 ID、回调结果和日报。
3. 用同一配置 `down` 后再 `up -d`，保持项目名及存储路径不变。核对数据、执行器和日志仍在，数据库日志中未再次执行初始化脚本。不要使用 `down -v` 或清空数据目录。

Admin waits for database TCP readiness. Check startup logs for the version, target and time zones. Use one writable primary per cluster and align JVM, JDBC and database session time zones (`Asia/Shanghai` here). Do not share full `compose config` output. At the configured URL (default `http://localhost:8080/`), change the initial password, check executor registration, run a sample job and record its ID, callback and daily report. Repeat `up -d` after `down` with the same project name, configuration and storage. Verify that data and logs persist, the executor returns online and initialization did not run again. Never use `down -v` or clear the data directory when retaining data.

[数据库初始化和授权 / Schema setup and grants](../doc/db/README.md) · [中文文档](../doc/XXL-JOB官方文档.md) · [English guide](../doc/XXL-JOB-English-Documentation.md)

## 隔离集群冒烟 / Isolated cluster smoke test

在 `docker/` 目录、完成 `mvn clean package` 后，使用 Python 3.9+、Docker Compose 2.24.4+ 和本地 Linux 容器执行。脚本用随机项目名和口令，不发布端口，不复用 `.env` 里的数据库目录。每次新建两个 Admin 和一个真实执行器，等待注册，启用隔离库中的示例任务，检查唯一成功回调、日报和重启持久性，最后只清理本次创建的项目和测试卷。

After packaging, run from `docker/` with Python 3.9+ and Compose 2.24.4+. Each run uses a disposable project and volumes without published ports. It checks registration, scheduling by two Admin nodes, callback, daily totals and persistence after recreation, then removes its test stack.

```sh
docker build -t xuxueli/xxl-job-admin:local ../xxl-job-admin
docker build -t xuxueli/xxl-job-executor-sample-springboot:local ../xxl-job-executor-samples/xxl-job-executor-sample-springboot
docker pull mysql:8.4
docker pull postgres:18-alpine
python verify-databases.py mysql
python verify-databases.py postgresql
```

另可在隔离的 MySQL 8.4 实例上演练 3.5.0 升级与回退。这个模式仅启动数据库和一台 Admin，使用独立的 3.5.0 建表基线。旧版启动后写入混合大小写的执行器组，只替换 Admin 镜像，依次启动新版、回退旧版，核对数据库容器、执行器组 ID 和名称不变。该演练不替代实际备份恢复验证。

For a separate upgrade rehearsal, the following commands start one Admin on the 3.5.0 MySQL baseline, swap only the Admin image and roll back. The database container, IDs and mixed-case group names must remain unchanged. Verify your actual backup and restore procedures separately.

```sh
docker pull xuxueli/xxl-job-admin:3.5.0
python verify-databases.py mysql --upgrade
```

## 本地冒烟记录（2026-12-28）

使用 `xuxueli/xxl-job-admin:local`、`xuxueli/xxl-job-executor-sample-springboot:local`、`mysql:8.4`（8.4.13）和 `postgres:18-alpine`（18.7）。两套环境都完成了双 Admin 启动、执行器注册、一次成功回调、日报刷新，以及 `down` 后重建仍只有一条执行日志。PostgreSQL 使用独立卷和 `xxl_job_app`。升级演练在 3.5.0 基线上依次启动旧版、新版和回退旧版，混合大小写执行器组保持不变。脚本结束后只删除本次项目和测试卷。

本次没有执行真实备份恢复，也没有覆盖宿主机端口上的手工页面操作。MySQL 首次初始化持久卷在这台机器上可能需要数分钟，就绪检查会等到正式实例接受 TCP 连接。
