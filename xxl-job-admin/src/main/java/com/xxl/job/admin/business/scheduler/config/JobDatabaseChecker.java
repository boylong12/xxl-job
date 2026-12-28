package com.xxl.job.admin.business.scheduler.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 启动前在同一连接上只读检查目标、表结构和调度锁，不执行迁移或修复。
 *
 * @author zhanghl-e
 * @date 2026-12-28 14:42:57
 */
public final class JobDatabaseChecker {
    private static final Logger logger = LoggerFactory.getLogger(JobDatabaseChecker.class);

    private static final Map<String, String> COLUMNS = Map.of(
            "xxl_job_group", "id app_name name address_type address_list access_token update_time",
            "xxl_job_registry", "id registry_group registry_key registry_value update_time",
            "xxl_job_info", "id job_group name author alarm_email schedule_type schedule_conf misfire_strategy "
                    + "executor_route_strategy executor_handler executor_param executor_block_strategy executor_timeout "
                    + "executor_fail_retry_count glue_type glue_source glue_remark glue_updatetime child_jobid "
                    + "trigger_status trigger_last_time trigger_next_time add_time update_time",
            "xxl_job_logglue", "id job_id glue_type glue_source glue_remark add_time update_time",
            "xxl_job_log", "id job_group job_id executor_address executor_handler executor_param executor_sharding_param "
                    + "executor_fail_retry_count trigger_time trigger_code trigger_msg handle_time handle_code handle_msg alarm_status",
            "xxl_job_log_report", "id trigger_day running_count suc_count fail_count update_time",
            "xxl_job_lock", "lock_name",
            "xxl_job_user", "id username password token role permission");
    private static final String TABLES = "('" + String.join("','", COLUMNS.keySet()) + "')";
    private static final Pattern LOWER_TEXT = Pattern.compile("lower\\(\\(?(username|app_name)\\)?::text\\)");

    private static final String COLUMN_SQL = """
            SELECT c.table_name, c.column_name, c.collation_name
            FROM information_schema.columns c
            JOIN information_schema.tables t ON t.table_schema = c.table_schema AND t.table_name = c.table_name
            WHERE t.table_type = 'BASE TABLE' AND c.table_schema = %s AND c.table_name IN %s
            """;
    private static final String MYSQL_KEYS = """
            SELECT table_name, index_name = 'PRIMARY', GROUP_CONCAT(column_name ORDER BY column_name)
            FROM information_schema.statistics
            WHERE table_schema = DATABASE() AND non_unique = 0 AND table_name IN %s
            GROUP BY table_name, index_name
            HAVING COUNT(sub_part) = 0 AND COUNT(column_name) = COUNT(*)
            """;
    // Use key columns only (not INCLUDE), and ignore partial, invalid or deferred indexes.
    private static final String POSTGRES_KEYS = """
            SELECT t.relname, i.indisprimary, string_agg(pg_get_indexdef(i.indexrelid, k.pos, true), ','
                    ORDER BY pg_get_indexdef(i.indexrelid, k.pos, true))
            FROM pg_catalog.pg_index i
            JOIN pg_catalog.pg_class t ON t.oid = i.indrelid
            JOIN pg_catalog.pg_namespace n ON n.oid = t.relnamespace
            CROSS JOIN LATERAL generate_series(1, i.indnkeyatts) AS k(pos)
            WHERE n.nspname = current_schema() AND t.relname IN %s
              AND i.indisunique AND i.indisvalid AND i.indimmediate AND i.indpred IS NULL
            GROUP BY t.relname, i.indexrelid, i.indisprimary
            """;

    private JobDatabaseChecker() {
    }

    public static void check(DataSource dataSource) {
        String target = "configured data source";
        try (Connection connection = JobDatabaseIdProvider.connect(dataSource);
             Statement statement = connection.createStatement()) {
            DatabaseMetaData metadata = connection.getMetaData();
            boolean postgres = "postgresql".equals(JobDatabaseIdProvider.identify(metadata));
            int major = metadata.getDatabaseMajorVersion();
            String version = major + "." + metadata.getDatabaseMinorVersion();
            int minimum = postgres ? 18 : 8;
            if (major < minimum) {
                logger.warn("XXL-JOB {} version {} is below the supported minimum {}.0; continuing checks",
                        metadata.getDatabaseProductName(), version, minimum);
            }

            String sessionSql = postgres
                    ? "SELECT current_database(), current_schema(), current_setting('TimeZone')"
                    : "SELECT DATABASE(), IF(@@session.time_zone = 'SYSTEM', "
                    + "CONCAT('SYSTEM (', @@system_time_zone, ')'), @@session.time_zone)";
            try (ResultSet rs = statement.executeQuery(sessionSql)) {
                rs.next();
                String schema = rs.getString(postgres ? 2 : 1);
                target = postgres ? rs.getString(1) + "." + schema : schema;
                if (postgres) {
                    checkSchema(metadata.getURL(), schema, target);
                }
                if (schema == null) {
                    throw new IllegalStateException("No accessible database/schema at " + target
                            + "; check the selected database, search path and permissions.");
                }
                logger.info("XXL-JOB database={} version={} target={} JVM time zone={} session time zone={}",
                        metadata.getDatabaseProductName(), version, target, ZoneId.systemDefault(), rs.getString(postgres ? 3 : 2));
            }

            List<String> missing = new ArrayList<>();
            checkColumns(statement, postgres, missing);
            if (missing.isEmpty()) {
                checkKeys(statement, postgres, missing);
                try (ResultSet rs = statement.executeQuery("SELECT 1 FROM xxl_job_lock WHERE lock_name = 'schedule_lock'")) {
                    if (!rs.next()) {
                        missing.add("xxl_job_lock.schedule_lock");
                    }
                }
            }
            if (!missing.isEmpty()) {
                String script = postgres ? "tables_xxl_job_postgresql.sql" : "tables_xxl_job.sql";
                throw new IllegalStateException("XXL-JOB database " + target + " missing: " + String.join(", ", missing)
                        + ". Only for an empty target, initialize with doc/db/" + script
                        + ". For existing data, check grants and have a DBA repair the schema or seed; do not reinitialize.");
            }
        } catch (SQLException e) {
            throw JobDatabaseIdProvider.failure("Cannot check XXL-JOB database " + target
                    + "; check connectivity, schema and grants", e);
        }
    }

    private static void checkSchema(String url, String actual, String target) {
        if (url == null || !url.contains("?")) {
            return;
        }
        for (String option : url.substring(url.indexOf('?') + 1).split("&")) {
            if (!option.startsWith("currentSchema=")) {
                continue;
            }
            String expected;
            try {
                expected = URLDecoder.decode(option.substring("currentSchema=".length()), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("Invalid PostgreSQL currentSchema encoding; check the JDBC configuration.");
            }
            if (expected.isBlank() || expected.contains(",") || !expected.equals(actual)) {
                // Never echo arbitrary text decoded from the JDBC query string.
                String name = expected.matches("[\\p{L}\\p{N}_$.-]+") ? expected : "<invalid>";
                throw new IllegalStateException("PostgreSQL currentSchema=" + name + " does not match " + target
                        + "; select one existing schema and grant USAGE to the runtime account.");
            }
        }
    }

    private static void checkColumns(Statement statement, boolean postgres, List<String> missing) throws SQLException {
        Map<String, Set<String>> columns = new HashMap<>();
        String sql = COLUMN_SQL.formatted(postgres ? "current_schema()" : "DATABASE()", TABLES);
        try (ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                String table = rs.getString(1);
                String column = rs.getString(2);
                columns.computeIfAbsent(table, key -> new HashSet<>()).add(column);
                boolean identifier = ("xxl_job_user".equals(table) && "username".equals(column))
                        || ("xxl_job_group".equals(table) && "app_name".equals(column));
                if (!postgres && identifier && (rs.getString(3) == null || !rs.getString(3).endsWith("_ci"))) {
                    missing.add("case-insensitive collation on " + table + "." + column);
                }
            }
        }
        COLUMNS.forEach((table, required) -> {
            if (!columns.containsKey(table)) {
                missing.add(table);
            } else {
                for (String column : required.split(" ")) {
                    if (!columns.get(table).contains(column)) {
                        missing.add(table + "." + column);
                    }
                }
            }
        });
    }

    private static void checkKeys(Statement statement, boolean postgres, List<String> missing) throws SQLException {
        Map<String, String> primary = new HashMap<>();
        COLUMNS.keySet().forEach(table -> primary.put(table, "xxl_job_lock".equals(table) ? "lock_name" : "id"));
        Map<String, String> unique = new HashMap<>();
        unique.put("xxl_job_registry", "registry_group,registry_key,registry_value");
        unique.put("xxl_job_log_report", "trigger_day");
        unique.put("xxl_job_group", postgres ? "lower(app_name)" : "app_name");
        unique.put("xxl_job_user", postgres ? "lower(username)" : "username");
        try (ResultSet rs = statement.executeQuery((postgres ? POSTGRES_KEYS : MYSQL_KEYS).formatted(TABLES))) {
            while (rs.next()) {
                String keys = rs.getString(3);
                if (postgres) {
                    // pg_get_indexdef renders the implicit VARCHAR to TEXT cast in lower(...).
                    keys = LOWER_TEXT.matcher(keys).replaceFirst("lower($1)");
                }
                (rs.getBoolean(2) ? primary : unique).remove(rs.getString(1), keys);
            }
        }
        primary.forEach((table, key) -> missing.add(table + " PRIMARY KEY(" + key + ")"));
        unique.forEach((table, key) -> missing.add(table + " UNIQUE(" + key + ")"));
    }
}
