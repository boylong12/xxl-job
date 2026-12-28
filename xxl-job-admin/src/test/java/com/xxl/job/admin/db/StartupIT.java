package com.xxl.job.admin.db;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.xxl.job.admin.business.scheduler.config.JobDatabaseChecker;
import com.xxl.job.admin.business.scheduler.config.JobDatabaseIdProvider;
import com.xxl.job.admin.business.scheduler.config.XxlJobAdminBootstrap;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.time.ZoneId;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 用隔离数据库验证启动顺序、驱动识别、目标隔离和只读检查。
 *
 * @author zhanghl-e
 * @date 2026-12-28 14:43:50
 */
class StartupIT extends DatabaseITSupport {
    private final JobDatabaseIdProvider provider = new JobDatabaseIdProvider();

    @Override
    protected void verify(DatabaseFixture db) throws Exception {
        assertThat(provider.getDatabaseId(db.dataSource())).isEqualTo(db.postgres() ? "postgresql" : "mysql");
        rejected(db.dataSource(), "xxl_job", "xxl_job_info", db.postgres()
                ? "doc/db/tables_xxl_job_postgresql.sql" : "doc/db/tables_xxl_job.sql");
        db.initialize();
        checkDriversAndVersions(db);
        if (db.postgres()) {
            checkSchemaIsolation(db);
        }
        checkMissingObjects(db);
    }

    @Test
    void unknownProductAndConnectionErrorsDoNotFallBack() throws Exception {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("UnknownDB");
        assertThat(assertThrows(IllegalStateException.class, () -> provider.getDatabaseId(source)))
                .hasMessageContaining("UnknownDB");
        rejected(source, "UnknownDB");

        when(source.getConnection()).thenThrow(new SQLException("jdbc:mysql://db?password=secret", "08001"));
        assertThat(assertThrows(IllegalStateException.class, () -> provider.getDatabaseId(source)))
                .hasMessageContaining("08001").hasMessageNotContaining("secret").hasNoCause();
        rejected(source, "Cannot connect", "08001");
    }

    private void checkDriversAndVersions(DatabaseFixture db) throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(JobDatabaseChecker.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            DataSourceProperties properties = new DataSourceProperties();
            properties.setUrl(withOption(db, "ApplicationName=private-marker"));
            properties.setUsername(db.username());
            properties.setPassword(db.password());
            properties.afterPropertiesSet();
            assertThat(properties.determineDriverClassName())
                    .isEqualTo(db.postgres() ? "org.postgresql.Driver" : "com.mysql.cj.jdbc.Driver");
            checkBootSource(properties);
            if (!db.postgres()) {
                properties.setDriverClassName("com.mysql.cj.jdbc.Driver");
                checkBootSource(properties);
            }
            String sessionZone = db.jdbc().queryForObject(
                    db.postgres() ? "SHOW TIME ZONE" : "SELECT @@session.time_zone", String.class);
            try (Connection connection = db.dataSource().getConnection()) {
                DatabaseMetaData md = connection.getMetaData();
                assertThat(logs.list).anySatisfy(event -> assertThat(event.getFormattedMessage()).contains(
                        "database=" + md.getDatabaseProductName(),
                        "version=" + md.getDatabaseMajorVersion() + "." + md.getDatabaseMinorVersion(),
                        "target=" + (db.postgres() ? "xxl_job.public" : "xxl_job"),
                        "JVM time zone=" + ZoneId.systemDefault(), "session time zone=" + sessionZone));
            }

            checkVersion(db, 99, 0);
            assertThat(logs.list).noneMatch(event -> event.getLevel() == Level.WARN);
            int minimum = db.postgres() ? 18 : 8;
            checkVersion(db, minimum - 1, 9);
            assertThat(logs.list).filteredOn(event -> event.getLevel() == Level.WARN)
                    .singleElement().satisfies(event -> assertThat(event.getFormattedMessage())
                            .contains((minimum - 1) + ".9", minimum + ".0"));
            assertThat(logs.list).allSatisfy(event -> assertThat(event.getFormattedMessage())
                    .doesNotContain("jdbc:", "private-marker", "password=", db.password()));
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    private static void checkBootSource(DataSourceProperties properties) {
        try (HikariDataSource source = properties.initializeDataSourceBuilder().type(HikariDataSource.class).build()) {
            source.setMaximumPoolSize(1);
            JobDatabaseChecker.check(source);
        }
    }

    // Only override the reported version. Every check still runs against the real database.
    private static void checkVersion(DatabaseFixture db, int major, int minor) throws Exception {
        try (Connection real = db.dataSource().getConnection()) {
            DataSource source = mock(DataSource.class);
            Connection connection = mock(Connection.class, delegatesTo(real));
            DatabaseMetaData md = mock(DatabaseMetaData.class, delegatesTo(real.getMetaData()));
            when(source.getConnection()).thenReturn(connection);
            doReturn(md).when(connection).getMetaData();
            doReturn(major).when(md).getDatabaseMajorVersion();
            doReturn(minor).when(md).getDatabaseMinorVersion();
            JobDatabaseChecker.check(source);
        }
    }

    private static void checkSchemaIsolation(DatabaseFixture db) throws Exception {
        JdbcTemplate admin = db.jdbc();
        admin.execute("CREATE SCHEMA scheduler");
        String url = withOption(db, "currentSchema=scheduler");
        DataSource owner = new DriverManagerDataSource(url, db.username(), db.password());
        db.runScript(owner, "db/tables_xxl_job_postgresql.sql");
        JobDatabaseChecker.check(owner);
        rejected(new DriverManagerDataSource(withOption(db, "currentSchema=absent"), db.username(), db.password()),
                "currentSchema=absent", "USAGE");
        rejected(new DriverManagerDataSource(withOption(db, "currentSchema=absent%2Cpublic"), db.username(), db.password()),
                "currentSchema", "xxl_job.public");

        String role = "runner_" + UUID.randomUUID().toString().replace("-", "");
        String password = UUID.randomUUID().toString();
        admin.execute("CREATE ROLE " + role + " LOGIN PASSWORD '" + password + "'");
        DataSource restricted = new DriverManagerDataSource(url, role, password);
        rejected(restricted, "currentSchema=scheduler", "USAGE");
        admin.execute("GRANT USAGE ON SCHEMA scheduler TO " + role);
        admin.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA scheduler TO " + role);
        admin.execute("GRANT USAGE ON ALL SEQUENCES IN SCHEMA scheduler TO " + role);
        JobDatabaseChecker.check(restricted);
        JdbcTemplate runtime = new JdbcTemplate(restricted);
        assertThat(runtime.queryForObject("SELECT has_schema_privilege('scheduler', 'CREATE')", Boolean.class)).isFalse();
        assertThat(runtime.queryForObject("SELECT has_sequence_privilege(pg_get_serial_sequence('xxl_job_info', 'id'),"
                + " 'USAGE')", Boolean.class)).isTrue();
        Integer id = runtime.queryForObject("INSERT INTO xxl_job_info(job_group, name, glue_type)"
                + " VALUES(1, 'restricted', 'BEAN') RETURNING id", Integer.class);
        assertThat(runtime.queryForObject("SELECT lock_name FROM xxl_job_lock WHERE lock_name='schedule_lock' FOR UPDATE",
                String.class)).isEqualTo("schedule_lock");
        assertThat(runtime.update("UPDATE xxl_job_info SET trigger_status=1 WHERE id=?", id)).isOne();
        Long log = runtime.queryForObject("INSERT INTO xxl_job_log(job_group, job_id, trigger_code, handle_code)"
                + " VALUES(1, ?, 200, 0) RETURNING id", Long.class, id);
        assertThat(runtime.update("UPDATE xxl_job_log SET handle_code=200 WHERE id=?", log)).isOne();
        assertThat(admin.queryForObject("SELECT count(*) FROM public.xxl_job_info WHERE name='restricted'", Integer.class))
                .isZero();
        admin.execute("DROP TABLE scheduler.xxl_job_logglue");
        rejected(restricted, "xxl_job.scheduler", "xxl_job_logglue", "repair");
        // Even if the effective path can resolve the missing table via public, the first schema must be complete.
        admin.execute("ALTER ROLE " + role + " SET search_path = scheduler, public");
        admin.execute("GRANT SELECT ON public.xxl_job_logglue TO " + role);
        DataSource fallback = new DriverManagerDataSource(db.url(), role, password);
        assertThat(new JdbcTemplate(fallback).queryForObject("SELECT count(*) FROM xxl_job_logglue", Integer.class)).isZero();
        rejected(fallback, "xxl_job.scheduler", "xxl_job_logglue");
    }

    private static void checkMissingObjects(DatabaseFixture db) {
        JdbcTemplate jdbc = db.jdbc();
        boolean pg = db.postgres();
        jdbc.update("DELETE FROM xxl_job_lock WHERE lock_name='schedule_lock'");
        missing(db, "schedule_lock");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM xxl_job_lock", Integer.class)).isZero();
        jdbc.update("INSERT INTO xxl_job_lock(lock_name) VALUES('schedule_lock')");
        jdbc.execute("ALTER TABLE xxl_job_lock DROP " + (pg ? "CONSTRAINT xxl_job_lock_pkey" : "PRIMARY KEY"));
        missing(db, "xxl_job_lock PRIMARY KEY(lock_name)");
        jdbc.execute("ALTER TABLE xxl_job_lock ADD PRIMARY KEY(lock_name)");

        jdbc.execute("ALTER TABLE xxl_job_registry DROP " + (pg ? "CONSTRAINT" : "INDEX") + " i_g_k_v");
        missing(db, "xxl_job_registry UNIQUE(registry_group,registry_key,registry_value)");
        jdbc.execute("CREATE UNIQUE INDEX other_registry ON xxl_job_registry(registry_key,registry_value,registry_group)");
        jdbc.execute("ALTER TABLE xxl_job_log_report DROP " + (pg ? "CONSTRAINT" : "INDEX") + " i_trigger_day");
        missing(db, "xxl_job_log_report UNIQUE(trigger_day)");
        jdbc.execute("CREATE UNIQUE INDEX other_day ON xxl_job_log_report(trigger_day)");
        jdbc.execute(pg ? "DROP INDEX i_username" : "DROP INDEX i_username ON xxl_job_user");
        jdbc.execute("CREATE UNIQUE INDEX wrong_user ON xxl_job_user(" + (pg ? "username" : "username(10)") + ")");
        missing(db, "xxl_job_user UNIQUE(" + (pg ? "lower(username)" : "username") + ")");
        jdbc.execute("CREATE UNIQUE INDEX other_user ON xxl_job_user(" + (pg ? "lower(username)" : "username") + ")");
        jdbc.execute(pg ? "DROP INDEX i_app_name" : "DROP INDEX i_app_name ON xxl_job_group");
        if (pg) {
            jdbc.execute("CREATE UNIQUE INDEX partial_app ON xxl_job_group(lower(app_name)) WHERE id < 10");
        }
        missing(db, "xxl_job_group UNIQUE(" + (pg ? "lower(app_name)" : "app_name") + ")");
        jdbc.execute("CREATE UNIQUE INDEX other_app ON xxl_job_group(" + (pg ? "lower(app_name)" : "app_name") + ")");
        JobDatabaseChecker.check(db.dataSource());

        jdbc.execute("ALTER TABLE xxl_job_info DROP COLUMN child_jobid");
        missing(db, "xxl_job_info.child_jobid");
        jdbc.execute("ALTER TABLE xxl_job_info ADD COLUMN child_jobid VARCHAR(255)");
        jdbc.execute("DROP TABLE xxl_job_logglue");
        missing(db, "xxl_job_logglue");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM xxl_job_info", Integer.class)).isEqualTo(4);
    }

    private static void missing(DatabaseFixture db, String item) {
        rejected(db.dataSource(), db.postgres() ? "xxl_job.public" : "xxl_job", item, "repair", "do not reinitialize");
    }

    private static void rejected(DataSource source, String... expected) {
        XxlJobAdminBootstrap previous = XxlJobAdminBootstrap.getInstance();
        XxlJobAdminBootstrap bootstrap = new XxlJobAdminBootstrap();
        ReflectionTestUtils.setField(bootstrap, "dataSource", source);
        IllegalStateException error = assertThrows(IllegalStateException.class, bootstrap::afterPropertiesSet);
        assertThat(error.getMessage()).contains(expected).doesNotContain("jdbc:", "password=", "secret");
        assertThat(XxlJobAdminBootstrap.getInstance()).isSameAs(previous);
        assertThat(bootstrap.getJobTriggerPoolHelper()).isNull();
        assertThat(bootstrap.getJobRegistryHelper()).isNull();
        assertThat(bootstrap.getJobCompleteHelper()).isNull();
        assertThat(ReflectionTestUtils.getField(bootstrap, "jobFailAlarmMonitorHelper")).isNull();
        assertThat(ReflectionTestUtils.getField(bootstrap, "jobLogReportHelper")).isNull();
        assertThat(ReflectionTestUtils.getField(bootstrap, "jobScheduleHelper")).isNull();
    }

    private static String withOption(DatabaseFixture db, String option) {
        return db.url() + (db.url().contains("?") ? "&" : "?") + option;
    }
}
