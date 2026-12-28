# XXL-JOB 调度中心数据库操作手册

同一份 Admin 发布物支持 MySQL 8.0+（默认，测试矩阵为 8.0、8.4）和 PostgreSQL 18+（测试矩阵为 18）。一个集群中的所有 Admin 必须指向同一可写主库、同一套表。改 JDBC URL 不会迁移数据。

- **已有 MySQL 3.5.0：只替换应用，不执行 SQL。** 参见下方原地升级步骤。
- 新 MySQL：在空的 `xxl_job` 库执行 [tables_xxl_job.sql](tables_xxl_job.sql)，该脚本含建库及 `USE xxl_job`。
- 新 PostgreSQL：先选定数据库及空 Schema，再执行 [tables_xxl_job_postgresql.sql](tables_xxl_job_postgresql.sql)。脚本不建库、不切换 Schema、不装扩展。

全量脚本只执行一次。若已有同名表，脚本会报错；不要跳过错误、清表重试或用全量脚本修复已有数据库。Admin 启动前只读检查，不会自动建表、升级或补写锁记录。

## 准备与时区

1. 记录版本、目标、现有表结构、授权及部署配置。备份数据和配置并验证可恢复性；在维护窗口执行，先停止可能写入目标的节点。
2. 将所有 Admin JVM（如 `-Duser.timezone=Asia/Shanghai`）、JDBC 和数据库会话对齐到同一业务时区。示例为 `Asia/Shanghai`，可整体替换。普通时间按本地时间精确到秒，调度时间戳 `trigger_last_time`、`trigger_next_time` 仍为毫秒。日报按当地零点到次日零点的左闭右开区间统计。注册心跳时间小于截止点才过期，等于截止点仍在线。
3. DBA 使用建表账号执行脚本；应用使用独立普通账号，密码通过凭据管理系统注入。下列命令从仓库根目录执行。上线前更改初始管理员密码和示例令牌，按需配置示例任务，勿将示例参数直接用于生产。

## MySQL 新部署

确认实例及 `xxl_job` 库为空或该库尚未创建。使用有相应建库、建表和写入权限的账号，不要加 `--force`：

```sh
mysql -h db -u dba -p --default-character-set=utf8mb4 < doc/db/tables_xxl_job.sql
```

以下假定 `xxl_job` 是专用库，账号已由 DBA 预建；将 `admin-host` 改为实际允许的应用来源。

```sql
GRANT SELECT, INSERT, UPDATE, DELETE ON `xxl_job`.* TO 'xxl_job_app'@'admin-host';
SHOW GRANTS FOR 'xxl_job_app'@'admin-host';
```

应用连接示例：`jdbc:mysql://db:3306/xxl_job?useUnicode=true&characterEncoding=UTF-8&autoReconnect=true&serverTimezone=Asia/Shanghai`。`serverTimezone` 不保证修改服务端会话时区；用实际连接核对以下结果，`SYSTEM` 表示还要核实服务器时区。

```sql
SELECT VERSION(), DATABASE(), @@session.time_zone, @@system_time_zone;
SELECT table_name, index_name, non_unique, column_name, seq_in_index
FROM information_schema.statistics WHERE table_schema = DATABASE()
ORDER BY table_name, index_name, seq_in_index;
```

MySQL DDL 可能隐式提交。中途失败先检查已创建的对象、备份和错误日志，由 DBA 确认恢复方案；不要假定整个脚本已回滚。

## PostgreSQL 新部署

以下以预建角色 `xxl_job_owner`（DDL）和 `xxl_job_app`（运行）为例。由 DBA 在维护库按需执行 `CREATE DATABASE xxl_job OWNER xxl_job_owner ENCODING 'UTF8';`，不要放在事务中。使用已有共享数据库时跳过建库，改用专用 Schema。运行角色不得为数据库、Schema 或表的所有者，也不应继承建表角色。

使用 `psql -X -v ON_ERROR_STOP=1 -h db -U xxl_job_owner -d xxl_job`，在**同一连接**内操作。以下选项二选一：

```sql
-- 选项 A：标准默认部署。先确认运行账号不指定 currentSchema 时也解析到 public。
SET search_path TO public;

-- 选项 B：自定义部署。改为执行以下两句（已有专用 Schema 时跳过创建）。
-- CREATE SCHEMA scheduler AUTHORIZATION xxl_job_owner;
-- SET search_path TO scheduler;

SET TIME ZONE 'Asia/Shanghai';
SELECT current_database(), current_schema(), current_user, current_setting('TimeZone');
SELECT n.nspname, c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE n.nspname = current_schema();
```

确认 `current_schema()` **恰好为所选目标**，目标为空且建表账号有 `CREATE` 权限，再在该会话执行：

```sql
\i doc/db/tables_xxl_job_postgresql.sql
```

脚本自带 `BEGIN` / `COMMIT`。出错立即停止，若仍在事务中则 `ROLLBACK`。不要将多个候选 Schema 放入搜索路径；不存在或无 `USAGE` 权限的目标可能被 PostgreSQL 忽略。应用示例：

- 标准默认：`jdbc:postgresql://db:5432/xxl_job`。未显式指定时使用有效搜索路径中的首个可用 Schema；同名用户 Schema 可能排在 `public` 前面。
- 显式指定：`jdbc:postgresql://db:5432/xxl_job?currentSchema=scheduler`。必须是单一已创建、已授权的 Schema。若改用 PostgreSQL，请移除原显式 MySQL 驱动配置，或将其改为 `org.postgresql.Driver`。

### PostgreSQL 授权

由有授权权限的 DBA 在目标库执行，以下以 `scheduler` 为例，默认部署将所有 `scheduler` 替换为 `public`。只授予本应用对象的权限；`FOR UPDATE` 需要锁表的 `UPDATE` 权限。不要给应用角色建库、建 Schema、建表或重置序列的权限。若 `PUBLIC` 或继承角色已有额外权限，需先评估其他应用影响，再由 DBA 收紧。

```sql
GRANT CONNECT ON DATABASE xxl_job TO xxl_job_app;
GRANT USAGE ON SCHEMA scheduler TO xxl_job_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
    scheduler.xxl_job_group, scheduler.xxl_job_registry, scheduler.xxl_job_info,
    scheduler.xxl_job_logglue, scheduler.xxl_job_log, scheduler.xxl_job_log_report,
    scheduler.xxl_job_user TO xxl_job_app;
GRANT SELECT, UPDATE ON TABLE scheduler.xxl_job_lock TO xxl_job_app;
GRANT USAGE ON SEQUENCE
    scheduler.xxl_job_group_id_seq, scheduler.xxl_job_registry_id_seq, scheduler.xxl_job_info_id_seq,
    scheduler.xxl_job_logglue_id_seq, scheduler.xxl_job_log_id_seq, scheduler.xxl_job_log_report_id_seq,
    scheduler.xxl_job_user_id_seq TO xxl_job_app;
```

用运行账号新建连接。自定义目标先执行 `SET search_path TO scheduler;` 模拟 JDBC `currentSchema`，默认部署不要手动改搜索路径。应命中正确目标，`can_create` 为假，七个序列均有 `USAGE`。在未启动调度的维护窗口验证锁行可取锁，随即回滚：

```sql
SELECT current_database(), current_schema(), current_user, current_setting('TimeZone'),
       has_schema_privilege(current_schema(), 'CREATE') AS can_create;
SELECT sequencename, has_sequence_privilege(format('%I.%I', schemaname, sequencename), 'USAGE')
FROM pg_sequences WHERE schemaname = current_schema() AND sequencename LIKE 'xxl_job_%';
BEGIN;
SELECT lock_name FROM xxl_job_lock WHERE lock_name = 'schedule_lock' FOR UPDATE NOWAIT;
ROLLBACK;
```

用 DBA 账号在同一目标检查索引及主键。下方三个序列仅在**全新初始化且尚未写入**时应分别为 `(3,false)`、`(5,false)`、`(2,false)`。不要用 `nextval` 做只读验证；并发和冲突写入可能产生正常的 ID 空洞。

```sql
SELECT t.relname, i.indisprimary, i.indisunique, pg_get_indexdef(i.indexrelid)
FROM pg_index i JOIN pg_class t ON t.oid = i.indrelid
WHERE t.relnamespace = current_schema()::regnamespace AND t.relname LIKE 'xxl_job_%' AND i.indisvalid
ORDER BY t.relname, i.indexrelid;
SELECT last_value, is_called FROM xxl_job_group_id_seq;
SELECT last_value, is_called FROM xxl_job_info_id_seq;
SELECT last_value, is_called FROM xxl_job_user_id_seq;
```

## 两库验收与故障处置

核对八张表均有主键，锁表为 `lock_name`，其他为 `id`。用户名、AppName 应不区分英文大小写且唯一（PostgreSQL 使用 `lower` 唯一索引）；注册表 `(registry_group, registry_key, registry_value)` 和日报表 `trigger_day` 分别唯一。锁记录必须恰好一条。全新部署还需确认管理员为 `1/admin/1`，任务 1 关联执行器 1，任务 2 至 4 关联执行器 2：

```sql
SELECT count(*) FROM xxl_job_lock WHERE lock_name = 'schedule_lock';
SELECT id, username, role FROM xxl_job_user WHERE id = 1;
SELECT j.id, j.job_group, g.app_name, j.executor_handler
FROM xxl_job_info j LEFT JOIN xxl_job_group g ON g.id = j.job_group
WHERE j.id BETWEEN 1 AND 4 ORDER BY j.id;
```

先启动一个 Admin，核对启动日志中的厂商、版本、数据库/Schema、JVM 和会话时区，再验证登录、执行器注册、新增任务、触发、回调及日报，最后扩展到其他节点。若目标、权限、列、唯一性或锁行异常，停止启动，核对连接和授权，再对照备份由 DBA 修复。不要借用其他 Schema 的同名对象。数据库回滚不能撤销已派发任务，故障恢复前检查执行记录，处理器需考虑幂等。

## 原地升级、增量脚本及回退

**本次 MySQL 3.5.0 无增量脚本、无 DDL、无数据转换。** 备份并记录历史用户、混合大小写 AppName、任务和日志的 ID 及关联；停旧节点，仅替换 Admin，保留原 URL、账号、显式驱动和时区。核对上述启动检查、业务链路和存量记录，不要求补索引、修改排序规则或回写标识符。回退时停新版、恢复旧应用和配置，无需反向 DDL。

后续发生结构变化时：

1. 同步更新两份全量脚本。在 `doc/db/upgrade/mysql/` 和 `doc/db/upgrade/postgresql/` 按需提供 `<起始版本>-to-<目标版本>.sql`（例如 `3.5.0-to-3.6.0.sql`）。每个库按版本提供连续、无分支的升级链，无变化时不建空文件。随脚本记录前置版本、目标、权限、备份、锁影响、停机窗口、执行顺序、数据校验及恢复步骤。
2. 在可销毁的隔离实例验证。`SchemaIT` 使用 `xxl-job-admin/src/test/resources/db/mysql-3.5.0.sql`（来自 Git 标签 `3.5.0` 的 `doc/db/tables_xxl_job.sql`，不随全量脚本更新）。首次提供 PostgreSQL 增量时同时冻结 `postgresql-<起始版本>.sql`。增量文件使用 UTF-8、分号分隔的 JDBC SQL；测试按版本执行并与全量初始化的业务结构、约束及存量关联对比。仓库根目录执行 `mvn clean verify -Pdb-integration-test`，可加 `-Ddb=mysql` 或 `-Ddb=postgresql`。
3. 正式环境由 DBA 复核并按确认的起止版本逐步执行，每步校验数据、结构、权限、序列和锁行，再替换应用。不要让 Admin 自动执行增量，不要在已升级库重复应用同一步骤。
4. 失败时停止所有新节点和写入，保留日志、数据卷与备份，按脚本恢复说明处理，必要时从已验证的备份恢复到匹配的应用版本。旧版 MySQL 专用 Admin 不能直接连接 PostgreSQL，系统不提供自动跨库回退或数据同步。
