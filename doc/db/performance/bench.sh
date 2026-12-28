#!/usr/bin/env bash
# Internal workload: run.ps1 supplies an empty, network-isolated container.
set -euo pipefail
if [[ $1 == postgres:* ]]; then
    server=postgres
    db=(psql -XqAt -F $'\t' -U postgres -v ON_ERROR_STOP=1)
    epoch="TIMESTAMP '2026-01-01' + n * INTERVAL '8 seconds'"
    analyze="ANALYZE"
    plan="EXPLAIN (ANALYZE, BUFFERS, WAL)"
    heartbeat="ON CONFLICT (registry_group,registry_key,registry_value) DO UPDATE SET update_time=EXCLUDED.update_time"
    report="ON CONFLICT (trigger_day) DO UPDATE SET running_count=EXCLUDED.running_count,
            suc_count=EXCLUDED.suc_count, fail_count=EXCLUDED.fail_count, update_time=EXCLUDED.update_time"
    blocked="SELECT count(*) FROM pg_stat_activity WHERE cardinality(pg_blocking_pids(pid)) > 0"
    start="SELECT clock_timestamp() AS t, pg_current_wal_insert_lsn() AS lsn \gset"
    finish="SELECT 'ms, WAL bytes', extract(epoch FROM clock_timestamp()-:'t'::timestamptz)*1000,
            pg_wal_lsn_diff(pg_current_wal_insert_lsn(), :'lsn');"
else
    server=mysqld
    db=(mysql -uroot --batch --raw --skip-column-names --unbuffered --default-character-set=utf8mb4)
    epoch="DATE_ADD('2026-01-01 00:00:00', INTERVAL (n * 8) SECOND)"
    analyze="ANALYZE TABLE"
    plan="EXPLAIN ANALYZE"
    heartbeat="AS incoming ON DUPLICATE KEY UPDATE update_time=incoming.update_time"
    report="ON DUPLICATE KEY UPDATE running_count=540, suc_count=9720, fail_count=540, update_time='2026-03-02'"
    blocked="SELECT count(*) FROM performance_schema.data_lock_waits"
    lsn="SELECT variable_value FROM performance_schema.global_status WHERE variable_name='Innodb_redo_log_current_lsn'"
    start="SET @lsn=($lsn), @t=NOW(6);"
    finish="SELECT 'ms, redo LSN delta', TIMESTAMPDIFF(MICROSECOND,@t,NOW(6))/1000, ($lsn)-@lsn;"
fi
sql() { "${db[@]}" <<< "$1;"; }
check() { [[ $1 == "$2" ]] || { echo "Expected $2, got $1" >&2; exit 1; }; }

# Ignore the entrypoint's transient bootstrap server.
until [[ $(</proc/1/comm) == "$server" ]] && sql 'SELECT 1' &>/dev/null; do
    (( SECONDS < 180 )) || exit 1
    sleep 1
done
"${db[@]}" < /tmp/schema.sql
if [[ $server == mysqld ]]; then db+=(xxl_job); fi
sql "SELECT version();
    CREATE TABLE digit (i int);
    INSERT INTO digit VALUES (0),(1),(2),(3),(4),(5),(6),(7),(8),(9);
    CREATE TABLE nums AS
       SELECT a.i + 10*b.i + 100*c.i AS n FROM digit a CROSS JOIN digit b CROSS JOIN digit c;
    INSERT INTO xxl_job_registry (registry_group,registry_key,registry_value,update_time)
       SELECT 'EXECUTOR','bench',concat('http://host-',n),'2026-04-04' FROM nums;
    INSERT INTO xxl_job_info (job_group,name,glue_type,trigger_status,trigger_next_time)
       SELECT CASE WHEN n%10 < 8 THEN 1 ELSE 2 END,concat('job-',n),'BEAN',
              CASE WHEN n%10=0 THEN 1 ELSE 0 END,
              CASE WHEN n%1000=0 THEN 1775000000000 ELSE 1775000060000 END
       FROM (SELECT a.n + b.n*1000 AS n FROM nums a CROSS JOIN nums b WHERE b.n < 100) jobs ORDER BY n;
    INSERT INTO xxl_job_log (job_group,job_id,trigger_time,trigger_code,handle_code,trigger_msg)
       SELECT CASE WHEN n%10 < 8 THEN 1 ELSE 2 END, CASE WHEN n%10 < 4 THEN 5 ELSE 5+n%100000 END,
              $epoch, 200, CASE WHEN n%100 < 5 THEN 0 WHEN n%100 >= 95 THEN 500 ELSE 200 END, repeat('x',80)
       FROM (SELECT a.n + b.n*1000 AS n FROM nums a CROSS JOIN nums b) logs ORDER BY n;
    DROP TABLE nums,digit;
    INSERT INTO xxl_job_log_report (trigger_day) VALUES ('2026-03-01');
    $analyze xxl_job_info, xxl_job_log, xxl_job_registry"
check "$(sql 'SELECT count(*) FROM xxl_job_log')" 1000000

pg_stats() {
    [[ $server == postgres ]] || return 0
    echo "--- PostgreSQL $1"
    "${db[@]}" -P tuples_only=off -c "SHOW autovacuum;
        SELECT relname,n_live_tup,n_dead_tup,n_tup_upd,n_tup_hot_upd,autovacuum_count,last_autovacuum,
               pg_relation_size(relid) AS heap_bytes,pg_indexes_size(relid) AS index_bytes
        FROM pg_stat_user_tables WHERE relname IN ('xxl_job_registry','xxl_job_log','xxl_job_info');
        SELECT wal_records,wal_fpi,wal_bytes FROM pg_stat_wal"
}
pg_stats before
read_plan() { echo "--- $1"; sql "$plan $2"; }
write_plan() {
    echo "--- $1"
    # MySQL EXPLAIN does not execute single-table writes; time the real DML separately.
    if [[ $server == mysqld ]]; then
        sql "EXPLAIN $2; $start $2; $finish"
    else
        sql "$plan $2"
    fi
}
lock="SELECT lock_name FROM xxl_job_lock WHERE lock_name='schedule_lock' FOR UPDATE"
read_plan lock "$lock"
coproc holder { "${db[@]}"; }
echo "BEGIN; $lock;" >&"${holder[1]}"
read -rt 10 key <&"${holder[0]}"
check "$key" schedule_lock
echo '--- lock waiter'
sql "BEGIN;
$start
$lock;
$finish
COMMIT" &
waiter=$!
deadline=$((SECONDS+10))
until [[ $(sql "$blocked") -gt 0 ]]; do
    (( SECONDS < deadline )) || { echo 'No lock wait observed' >&2; exit 1; }
    sleep 0.05
done
echo 'Wait confirmed; holding for 1 more second'
sleep 1
echo 'COMMIT;' >&"${holder[1]}"
wait "$waiter"

read_plan schedule "SELECT * FROM xxl_job_info WHERE trigger_status=1 AND trigger_next_time<=1775000005000 ORDER BY id LIMIT 100"
write_plan advance "UPDATE xxl_job_info SET
    trigger_last_time=CASE id WHEN 5 THEN 1775000000000 WHEN 1005 THEN 1775000000000 ELSE trigger_last_time END,
    trigger_next_time=CASE id WHEN 5 THEN 1775000060000 WHEN 1005 THEN 1775000060000 ELSE trigger_next_time END,
    trigger_status=CASE id WHEN 5 THEN 1 WHEN 1005 THEN 1 ELSE trigger_status END
    WHERE id IN (5,1005) AND trigger_status=1"
check "$(sql 'SELECT count(*) FROM xxl_job_info WHERE trigger_last_time=1775000000000')" 2
beat="INSERT INTO xxl_job_registry (registry_group,registry_key,registry_value,update_time)"
write_plan heartbeat "$beat VALUES ('EXECUTOR','bench','http://host-0','2026-04-04 00:00:30') $heartbeat"
echo '--- 1000 heartbeat conflicts'
{
    echo "$start"
    printf "$beat VALUES ('EXECUTOR','bench','http://host-%d','2026-04-04 00:01:00') $heartbeat;\n" {0..999}
    echo "$finish"
} | "${db[@]}"
check "$(sql "SELECT count(*) FROM xxl_job_registry WHERE update_time='2026-04-04 00:01:00'")" 1000
read_plan online "SELECT * FROM xxl_job_registry WHERE update_time>='2026-04-04 00:01:00'"

for offset in 0 500000; do
    read_plan "page $offset" "SELECT * FROM xxl_job_log WHERE job_group=1 ORDER BY id DESC LIMIT 20 OFFSET $offset"
done
read_plan count "SELECT count(1) FROM xxl_job_log WHERE job_group=1"
daily="SELECT count(*), count(CASE WHEN trigger_code IN (0,200) AND handle_code=0 THEN 1 END),
       count(CASE WHEN handle_code=200 THEN 1 END)
       FROM xxl_job_log WHERE trigger_time>='2026-03-01' AND trigger_time<'2026-03-02'"
read_plan daily "$daily"
check "$(sql "$daily")" $'10800\t540\t9720'
write_plan refresh "INSERT INTO xxl_job_log_report (trigger_day,running_count,suc_count,fail_count,update_time)
    VALUES ('2026-03-01',540,9720,540,'2026-03-02') $report"
check "$(sql 'SELECT running_count,suc_count,fail_count FROM xxl_job_log_report')" $'540\t9720\t540'
clear="SELECT id FROM xxl_job_log WHERE trigger_time<='2026-02-01' ORDER BY id LIMIT 1000"
read_plan candidates "$clear"
ids=$(sql "$clear")
write_plan delete "DELETE FROM xxl_job_log WHERE id IN (${ids//$'\n'/,})"
check "$(sql 'SELECT count(*) FROM xxl_job_log')" 999000

pg_stats after
echo 'Checks passed: 1000000 logs, 2 advanced, 1000 heartbeats, daily 540/9720/540, 1000 deleted'
