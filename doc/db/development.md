# Admin 双库 SQL 开发规范

同一个 Admin 发布物、同一组 Mapper 接口和 XML 服务于 MySQL 8.0/8.4 与 PostgreSQL 18。每次启动只连接一个可写主库。Controller、Service 和调度线程只处理业务参数与结果，不读取 JDBC URL、厂商名或 `databaseId` 来决定 SQL。

## 写公共 SQL

- 使用无库名、无 Schema 前缀的小写表名和列名，不用反引号或依赖大小写的带引号标识符。值使用 MyBatis `#{...}` 绑定；不要拼接用户输入。用 `COALESCE` 处理空值，聚合结果用小写列别名和显式 `resultMap`，不依赖驱动返回的 Map 键大小写。
- 列表与计数引用同一段筛选 SQL。分页用 `LIMIT #{pagesize} OFFSET #{offset}`，仅取前 N 条用 `LIMIT #{pagesize}`。按业务键排序后用唯一键兜底。稳定顺序针对同一数据集；并发增删时偏移分页不保证快照一致。
- 英文模糊检索使用 `LOWER(t.name) LIKE CONCAT('%', LOWER(#{name}), '%')`。用户名、AppName 的等值查找使用 `LOWER(列) = LOWER(#{值})`，与 PostgreSQL 唯一表达式索引一致。不要假定两库在任意地区的 Unicode 规则相同，也不要假定前导 `%` 能使用普通索引。
- 新用户名由服务端去首尾空格并按 `Locale.ROOT` 转小写；新 AppName 长度为 4～64，仅允许 `[a-z][a-z0-9-]*`。查重只提供提前提示，数据库唯一约束才负责并发互斥，写入时将 `DuplicateKeyException` 转换成重复提示。保留旧名称原值；通信中的 AppName、令牌、地址以及密码不能按搜索规则折叠。
- 普通新增使用 `useGeneratedKeys="true" keyProperty="id" keyColumn="id"`。通过写入实体取得主键并回查记录，不能把 Mapper 返回的影响行数当作主键。日志、注册记录使用 `BIGINT`，Java 参数、集合与返回值保持 `long`/`Long`。序列和自增列允许空洞。
- 普通时间按统一业务时区和秒精度绑定，调度时间戳保留毫秒。按最近 N 条保留时先将空时间置后，再按时间、ID 降序，例如 `ORDER BY CASE WHEN update_time IS NULL THEN 1 ELSE 0 END, update_time DESC, id DESC`。内外层使用相同任务范围；保留 `SELECT id FROM (... LIMIT ...) kept` 派生表，兼容 MySQL 对 `IN` 子查询和同表删除的限制。

## 八个 Mapper 的审查要点

映射位于 `xxl-job-admin/src/main/resources/mapper/`。以下名称均省略 `XxlJob` 前缀和 `Mapper.xml` 后缀。

- `framework/User`、`business/Group`：大小写查重、筛选与计数，实体主键回填。更新不改写用户名或 AppName。管理端查重不能替代通信缓存的精确匹配。
- `business/Info`、`business/Lock`：任务列表按 ID 降序，调度候选按 ID 升序；批量更新保留 `trigger_status = 1`。`schedule_lock` 的 `FOR UPDATE`、扫描和更新必须使用同一事务连接。
- `business/Log`、`business/LogGlue`：核对新增主键、触发与回调关联、同秒和空时间保留、分批删除的确切 ID，告警更新须比较旧状态。`findLogReport` 使用当地日历的 `[当日零点, 次日零点)` 窗口，空聚合按零处理。
- `business/Registry`、`business/LogReport`：一次巡检共用同一截止时间，过期 `<`、在线 `>=`，删除时复核；日报按日覆盖计数，不能累加。两处冲突写入均不根据影响行数推断是新增还是刷新。

只有原子冲突写入 `registrySaveOrUpdate` 和 `saveOrUpdate` 需要方言：在各自 XML 的同一语句 ID 下用 `databaseId="mysql"` 与 `databaseId="postgresql"` 配对，分别使用 `ON DUPLICATE KEY UPDATE` 和 `ON CONFLICT ... DO UPDATE`。冲突键是注册三元组与日报日键。若必须新增方言，评审时说明公共 SQL 无法保证的语义，补齐两种实现和同一组行为测试，不复制整套 Mapper。

## 合入前验证

在仓库根目录执行 `mvn clean verify -Pdb-integration-test`，核对三个真实数据库环境均有有效报告。局部复现可追加 `-Ddb=mysql` 或 `-Ddb=postgresql`。`CrudIT` 使用隔离库校验名称与通信边界、并发唯一冲突、分页、64 位日志派发回调和清理。不得在业务库执行测试中的序列调整。

涉及结构变更时，同时核对 `tables_xxl_job.sql`、`tables_xxl_job_postgresql.sql`、适用的 `upgrade/{mysql,postgresql}/` 增量脚本、存量升级测试及中英文说明。索引变更应另附真实数据分布下的执行计划和读写代价；不要把压测并入普通功能验证。
