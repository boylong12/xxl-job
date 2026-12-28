package com.xxl.job.admin.db;

import com.xxl.job.admin.business.scheduler.config.JobDatabaseChecker;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.io.FileSystemResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Full installation, schema isolation and in-place upgrades on disposable databases.
 *
 * @author zhanghl-e
 * @date 2026-12-28 14:43:35
 */
class SchemaIT extends DatabaseITSupport {

    private static final List<String> TABLES = List.of("xxl_job_group", "xxl_job_info", "xxl_job_lock",
            "xxl_job_log", "xxl_job_log_report", "xxl_job_logglue", "xxl_job_registry", "xxl_job_user");
    private static final String POSTGRES_SCRIPT = "db/tables_xxl_job_postgresql.sql";

    @Override
    protected void verify(DatabaseFixture db) throws Exception {
        db.initialize();
        JdbcTemplate jdbc = db.jdbc();
        String target = db.postgres() ? "public" : "xxl_job";
        verifyInstallation(db, db.dataSource(), target);
        var fresh = columns(jdbc, db.postgres());

        if (db.postgres()) {
            var original = snapshot(jdbc, true);
            jdbc.execute("CREATE SCHEMA scheduler");
            DataSource custom = postgresSchema(db, "scheduler");
            db.runScript(custom, POSTGRES_SCRIPT);
            verifyInstallation(db, custom, "scheduler");
            assertEquals(fresh, columns(new JdbcTemplate(custom), true));
            assertEquals(original, snapshot(jdbc, true), "custom schema changed public tables or sequences");
        }
        verifyUpgrade(db, fresh);
    }

    private static DataSource postgresSchema(DatabaseFixture db, String schema) {
        String url = db.url() + (db.url().contains("?") ? "&" : "?") + "currentSchema=" + schema;
        return new DriverManagerDataSource(url, db.username(), db.password());
    }

    private void verifyInstallation(DatabaseFixture db, DataSource source, String target) throws Exception {
        JdbcTemplate jdbc = new JdbcTemplate(source);
        verifyCatalog(jdbc, db.postgres(), target);
        verifySeeds(jdbc);
        insertHistory(jdbc);
        verifyUniqueness(jdbc);
        var before = snapshot(jdbc, db.postgres());

        // Use a fresh connection: a failed PostgreSQL script leaves its transaction aborted.
        DataSource retry = "scheduler".equals(target) ? postgresSchema(db, target)
                : new DriverManagerDataSource(db.url(), db.username(), db.password());
        String script = db.postgres() ? POSTGRES_SCRIPT : "db/tables_xxl_job.sql";
        Exception failure = assertThrows(Exception.class, () -> db.runScript(retry, script));
        SQLException sql = assertInstanceOf(SQLException.class, NestedExceptionUtils.getMostSpecificCause(failure));
        assertEquals(db.postgres() ? "42P07" : "42S01", sql.getSQLState(), sql::getMessage);
        assertEquals(before, snapshot(jdbc, db.postgres()));
        verifyHistory(jdbc);
    }

    private static void verifyCatalog(JdbcTemplate jdbc, boolean postgres, String target) {
        String schema = postgres ? "current_schema()" : "database()";
        assertEquals(target, jdbc.queryForObject("SELECT " + schema, String.class));
        assertEquals(TABLES, jdbc.queryForList("""
                SELECT table_name FROM information_schema.tables
                WHERE table_schema = ? AND table_type = 'BASE TABLE'
                """, String.class, target).stream().sorted().toList());
        assertEquals(TABLES.stream().map(t -> t + (t.equals("xxl_job_lock") ? ".lock_name" : ".id")).toList(),
                jdbc.queryForList("""
                        SELECT concat(tc.table_name, '.', k.column_name)
                        FROM information_schema.table_constraints tc
                        JOIN information_schema.key_column_usage k
                          ON k.table_schema = tc.table_schema AND k.table_name = tc.table_name
                          AND k.constraint_name = tc.constraint_name
                        WHERE tc.table_schema = ? AND tc.constraint_type = 'PRIMARY KEY'
                        """, String.class, target).stream().sorted().toList());

        if (postgres) {
            assertEquals(0, jdbc.queryForObject("""
                    SELECT count(*) FROM pg_class t JOIN pg_attribute a ON t.oid = a.attrelid
                    WHERE t.relnamespace = current_schema()::regnamespace AND t.relkind = 'r'
                      AND a.attnum > 0 AND NOT a.attisdropped
                      AND (col_description(t.oid, a.attnum) IS NULL OR obj_description(t.oid, 'pg_class') IS NULL)
                    """, Integer.class));
            assertEquals(7, jdbc.queryForObject("""
                    SELECT count(*) FROM information_schema.columns WHERE table_schema = current_schema()
                      AND column_name = 'id' AND identity_generation = 'BY DEFAULT'
                    """, Integer.class));
            assertEquals(0, jdbc.queryForObject("""
                    SELECT count(*) FROM information_schema.columns WHERE table_schema = current_schema()
                      AND data_type LIKE 'timestamp%' AND (data_type <> 'timestamp without time zone' OR datetime_precision <> 0)
                    """, Integer.class));
            assertEquals(List.of("alarm_status", "handle_code", "job_group", "job_id", "trigger_time"),
                    jdbc.queryForList("""
                            SELECT a.attname FROM pg_index i JOIN pg_attribute a
                              ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0]
                            WHERE i.indrelid = 'xxl_job_log'::regclass AND NOT i.indisprimary AND i.indisvalid
                            ORDER BY a.attname
                            """, String.class));
        }
    }

    private static void verifySeeds(JdbcTemplate jdbc) {
        assertEquals(List.of("schedule_lock"), jdbc.queryForList("SELECT lock_name FROM xxl_job_lock", String.class));
        assertEquals(List.of("1:admin:1"), jdbc.queryForList(
                "SELECT concat(id, ':', username, ':', role) FROM xxl_job_user", String.class));
        assertEquals(List.of("1:xxl-job-executor-sample", "2:xxl-job-executor-sample-ai"), jdbc.queryForList(
                "SELECT concat(id, ':', app_name) FROM xxl_job_group ORDER BY id", String.class));
        assertEquals(List.of("1:1:demoJobHandler", "2:2:ollamaJobHandler", "3:2:difyWorkflowJobHandler",
                "4:2:openClawJobHandler"), jdbc.queryForList(
                "SELECT concat(id, ':', job_group, ':', executor_handler) FROM xxl_job_info ORDER BY id", String.class));
    }

    private static void insertHistory(JdbcTemplate jdbc) {
        jdbc.update("INSERT INTO xxl_job_group(app_name, name) VALUES ('Old-Executor', '历史执行器')");
        assertEquals(3, jdbc.queryForObject("SELECT id FROM xxl_job_group WHERE app_name='Old-Executor'", Integer.class));
        jdbc.update("INSERT INTO xxl_job_user(username, password, role, permission) VALUES ('OldUser', 'fixture', 0, '3')");
        jdbc.update("INSERT INTO xxl_job_info(job_group, name, glue_type) VALUES (3, '历史任务', 'BEAN')");
        jdbc.update("INSERT INTO xxl_job_log(job_group, job_id, trigger_code, handle_code, alarm_status) VALUES (3, 5, 200, 200, -1)");
        verifyHistory(jdbc);
    }

    private static void verifyHistory(JdbcTemplate jdbc) {
        assertEquals(List.of("2:OldUser:3:Old-Executor:5:历史任务:1:-1"), jdbc.queryForList("""
                SELECT concat(u.id, ':', u.username, ':', g.id, ':', g.app_name, ':', j.id, ':', j.name, ':', l.id, ':', l.alarm_status)
                FROM xxl_job_user u JOIN xxl_job_group g ON u.permission = concat('', g.id)
                JOIN xxl_job_info j ON j.job_group = g.id
                JOIN xxl_job_log l ON l.job_id = j.id AND l.job_group = g.id
                WHERE u.id = 2
                """, String.class));
    }

    private static void verifyUniqueness(JdbcTemplate jdbc) {
        assertThrows(DuplicateKeyException.class, () -> jdbc.update(
                "INSERT INTO xxl_job_group(app_name, name) VALUES ('OLD-EXECUTOR', 'duplicate')"));
        assertThrows(DuplicateKeyException.class, () -> jdbc.update(
                "INSERT INTO xxl_job_user(username, password, role) VALUES ('olduser', 'fixture', 0)"));
        String registry = "INSERT INTO xxl_job_registry(registry_group, registry_key, registry_value) VALUES ('EXECUTOR', 'Old-Executor', 'address')";
        String report = "INSERT INTO xxl_job_log_report(trigger_day) VALUES ('2026-01-01 00:00:00')";
        jdbc.update(registry);
        jdbc.update(report);
        assertThrows(DuplicateKeyException.class, () -> jdbc.update(registry));
        assertThrows(DuplicateKeyException.class, () -> jdbc.update(report));
    }

    private static Map<String, Object> snapshot(JdbcTemplate jdbc, boolean postgres) {
        Map<String, Object> state = new LinkedHashMap<>();
        for (String table : TABLES) {
            String key = table.equals("xxl_job_lock") ? "lock_name" : "id";
            state.put(table, jdbc.queryForList("SELECT * FROM " + table + " ORDER BY " + key));
            if (postgres && key.equals("id")) {
                state.put(table + ".sequence", jdbc.queryForMap("SELECT last_value, is_called FROM " + table + "_id_seq"));
            } else if (!postgres) {
                // Includes the current AUTO_INCREMENT counter without information_schema statistics caching.
                state.put(table + ".ddl", jdbc.queryForObject("SHOW CREATE TABLE " + table, (rs, n) -> rs.getString(2)));
            }
        }
        return state;
    }

    private static List<Map<String, Object>> columns(JdbcTemplate jdbc, boolean postgres) {
        String details = postgres ? "data_type, identity_generation" : "column_type, extra";
        String schema = postgres ? "current_schema()" : "database()";
        return jdbc.queryForList("""
                SELECT table_name, column_name, is_nullable, column_default, character_maximum_length,
                       datetime_precision, collation_name, %s
                FROM information_schema.columns WHERE table_schema = %s ORDER BY table_name, column_name
                """.formatted(details, schema));
    }

    private void verifyUpgrade(DatabaseFixture db, List<Map<String, Object>> fresh) throws Exception {
        String vendor = db.postgres() ? "postgresql" : "mysql";
        List<Path> upgrades = upgradeScripts(vendor);
        DataSource source;
        String target;
        if (db.postgres()) {
            if (upgrades.isEmpty()) {
                return; // PostgreSQL has no earlier supported release yet.
            }
            target = "upgrade_it";
            db.jdbc().execute("CREATE SCHEMA " + target);
            source = postgresSchema(db, target);
        } else {
            // Only discard the tables just created in this fixture's private MySQL database.
            target = "xxl_job";
            db.jdbc().execute("DROP TABLE " + String.join(", ", TABLES));
            var legacy = new DriverManagerDataSource(db.url(), db.username(), db.password());
            legacy.setDriverClassName("com.mysql.cj.jdbc.Driver");
            Properties options = new Properties();
            options.setProperty("useUnicode", "true");
            options.setProperty("characterEncoding", "UTF-8");
            options.setProperty("autoReconnect", "true");
            options.setProperty("serverTimezone", "Asia/Shanghai");
            legacy.setConnectionProperties(options);
            source = legacy;
        }

        String version = db.postgres() ? upgrades.get(0).getFileName().toString().split("-to-")[0] : "3.5.0";
        db.runScript(source, "db/" + vendor + "-" + version + ".sql");
        JdbcTemplate jdbc = new JdbcTemplate(source);
        verifySeeds(jdbc);
        insertHistory(jdbc);
        var before = snapshot(jdbc, db.postgres());
        for (Path script : upgrades) {
            String name = script.getFileName().toString();
            assertTrue(name.startsWith(version + "-to-"), "Missing upgrade step from " + version + ": " + name);
            var populator = new ResourceDatabasePopulator(new FileSystemResource(script));
            populator.setSqlScriptEncoding("UTF-8");
            populator.execute(source);
            version = name.substring(name.indexOf("-to-") + 4, name.length() - 4);
        }
        JobDatabaseChecker.check(source);
        verifyCatalog(jdbc, db.postgres(), target);
        assertEquals(fresh, columns(jdbc, db.postgres()));
        verifyHistory(jdbc);
        if (upgrades.isEmpty()) {
            assertEquals(before, snapshot(jdbc, false), "3.5.0 upgrade must not change DDL, data or counters");
        }
        verifyUniqueness(jdbc);
    }

    private static List<Path> upgradeScripts(String vendor) throws Exception {
        Path ddl = Path.of("doc", "db");
        if (!Files.isDirectory(ddl)) {
            ddl = Path.of("..").resolve(ddl);
        }
        assertTrue(Files.isRegularFile(ddl.resolve("tables_xxl_job.sql")), "Cannot locate doc/db");
        Path directory = ddl.resolve("upgrade").resolve(vendor);
        if (Files.notExists(directory)) {
            return List.of();
        }
        try (var files = Files.list(directory)) {
            return files.filter(p -> p.toString().endsWith(".sql"))
                    .sorted(Comparator.comparing(p -> Runtime.Version.parse(
                            p.getFileName().toString().split("-to-")[0].replaceFirst("(\\.0)+$", ""))))
                    .toList();
        }
    }
}
