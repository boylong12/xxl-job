# 调度集群：互斥、故障与恢复

同一集群的所有 Admin 节点必须连接**同一可写主库、同一数据库和同一套表**。不要把扫描分流到只读副本，或让不同节点使用不同的 PostgreSQL `currentSchema`。切主时先隔离旧主，确认新主已接管写入，再检查各节点的实际连接目标。统一 JVM、JDBC 和数据库会话时区，并同步节点时钟。

## 正常轮次

`JobScheduleHelper` 使用 Spring `TransactionTemplate` 和数据库默认隔离级别。在同一个连接上先通过 `SELECT ... FOR UPDATE` 锁定 `xxl_job_lock` 的 `schedule_lock` 行，再读取当前时间、扫描任务并分批更新调度时间。全部批次成功才提交。正常竞争时，后取得锁的节点读取已提交的新时间，不会再次推进同一个到期点。批量更新仅作用于 `trigger_status = 1` 的任务；扫描后已提交的停止操作不会被覆盖。

锁行是永久种子数据，不是表示某节点在线的租约。**不要删除锁行来解锁**。锁随数据库事务结束而释放；断网时，服务端可能要到检测到连接断开才会清理事务。

## 按日志排查

1. `Missing xxl_job_lock.schedule_lock`：本轮未取得锁记录，跳过扫描、派发和更新时间。核对连接目标及下方查询。确认目标正确、主键完好且记录确实缺失后，由 DBA 备份并在维护窗口恢复唯一的 `schedule_lock` 行并提交。不要在已有库重跑全量脚本。
2. `Failed to acquire xxl_job_lock.schedule_lock`：按异常链排查表可见性、锁定权限、连接错误、锁等待及阻塞事务。由 DBA 处理阻塞源，不要绕过锁或改用副本。正在运行的节点会在后续轮次重新取锁；启动检查失败的节点需修复后重新启动。
3. `scheduleBatchUpdate failed`：按 `batch`、`jobIds` 定位出错批次和底层 SQL 错误。未提交的前序批次也会回滚。若出现 `Failed to calculate next trigger time`，按 `jobId` 检查调度配置并修正或暂停异常任务。
4. `schedule transaction failed`：检查异常链区分事务开始、提交或回滚失败。断连或未收到提交确认时，不能仅凭客户端异常断定数据库已回滚。核对主库事务状态、任务时间及执行日志；必要时先暂停受影响任务，再决定是否补偿。

在与 Admin 相同的数据库和 Schema 上执行以下只读查询（将 `:job_id` 替换为实际任务 ID）：

```sql
SELECT lock_name FROM xxl_job_lock WHERE lock_name = 'schedule_lock';
SELECT id, trigger_status, trigger_last_time, trigger_next_time
FROM xxl_job_info WHERE id = :job_id;
SELECT id, trigger_time, trigger_code, handle_time, handle_code, alarm_status
FROM xxl_job_log WHERE job_id = :job_id ORDER BY id DESC LIMIT 20;
```

第一条查询应只返回一行，且值为 `schedule_lock`；它仅验证记录存在，不证明当前没有锁等待。恢复后观察后续轮次、毫秒调度时间和执行器回调，确认仍运行的任务按配置推进、已停止的任务保持停止。逾期任务按其过期策略处理。

## 重试与补偿边界

数据库回滚不能撤销已提交给派发线程池的请求、已经执行的业务操作或已放入内存时间轮的任务。进程退出也可能丢失尚未派发的时间轮数据。不要在提交状态未知时直接重放整批任务。用任务 ID、调度时间、日志 ID 和业务流水核对实际结果；执行器应按业务键实现幂等，不能只靠单次日志 ID 去重。

失败监控通过 `alarm_status` 从 `0` 条件更新到 `-1` 争取处理权，获权节点按剩余次数重试并记录告警结果。若节点在处理中退出且状态长期停留在 `-1`，先核实原执行、重试日志和告警投递状态，再按业务流程处置，避免盲目重置导致重复重试。

## 隔离环境复验

在可运行容器的开发机或 CI 上执行 `mvn clean verify -Pdb-integration-test`，查看 Admin 的 Failsafe `ScheduleIT` 报告。用例在隔离数据库中移除锁行、临时重命名锁表、令第二批违反检查约束、主动中断 JDBC 连接，并验证双连接竞争、恢复与并发停止。**不要在运行中的业务库复现这些破坏性步骤。** 外部执行器和告警渠道由测试替身接收，实际网络、切主和通知链路仍需单独演练。
