package com.xxl.job.admin.db;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Each test suite owns a new container; never use an application data source.
 *
 * @author zhanghl-e
 * @date 2026-12-28 14:48:48
 */
abstract class DatabaseITSupport {
    private record Target(String vendor, String version) {
        String image() {
            return vendor.equals("mysql") ? "mysql:" + version : "postgres:" + version + "-alpine";
        }
    }

    private static final List<Target> MATRIX = List.of(
            new Target("mysql", "8.0"), new Target("mysql", "8.4"), new Target("postgresql", "18"));

    @TestFactory
    Stream<DynamicTest> databases() {
        String vendor = System.getProperty("db");
        String version = System.getProperty("db.version");
        var targets = MATRIX.stream()
                .filter(t -> vendor == null || vendor.equals(t.vendor()))
                .filter(t -> version == null || version.equals(t.version())).toList();
        if (targets.isEmpty()) {
            throw new IllegalArgumentException("Unsupported db=" + vendor + ", db.version=" + version);
        }
        return targets.stream().map(t -> DynamicTest.dynamicTest(t.image(), () -> run(t)));
    }

    private void run(Target target) throws Exception {
        System.out.println("Starting database verification: " + target.image());
        boolean pg = target.vendor().equals("postgresql");
        int port = pg ? 5432 : 3306;
        String password = UUID.randomUUID().toString();
        try (var container = new GenericContainer<>(target.image())
                .withExposedPorts(port)
                .withTmpFs(Map.of(pg ? "/var/lib/postgresql" : "/var/lib/mysql", "rw"))
                .withEnv(pg ? "POSTGRES_DB" : "MYSQL_DATABASE", "xxl_job")
                .withEnv(pg ? "POSTGRES_PASSWORD" : "MYSQL_ROOT_PASSWORD", password)
                .waitingFor(Wait.forSuccessfulCommand(pg
                        ? "pg_isready -h 127.0.0.1 -U postgres -d xxl_job"
                        : "MYSQL_PWD=\"$MYSQL_ROOT_PASSWORD\" mysql -h127.0.0.1 -uroot xxl_job -e 'SELECT 1'"))
                .withStartupTimeout(Duration.ofMinutes(2))) {
            if (!pg) {
                container.withEnv("MYSQL_ROOT_HOST", "%");
            }
            container.start();
            String url = "jdbc:" + target.vendor() + "://" + container.getHost() + ":"
                    + container.getMappedPort(port) + "/xxl_job" + (pg ? "" : "?allowPublicKeyRetrieval=true&useSSL=false");
            var db = new DatabaseFixture(url, pg ? "postgres" : "root", password, pg);
            try (var connection = db.dataSource().getConnection()) {
                var metadata = connection.getMetaData();
                String actual = metadata.getDatabaseMajorVersion() + (pg ? "" : "." + metadata.getDatabaseMinorVersion());
                assertEquals(target.version(), actual);
                System.out.println("Database verification: " + metadata.getDatabaseProductName() + " "
                        + metadata.getDatabaseProductVersion());
            }
            verify(db);
        }
    }

    protected abstract void verify(DatabaseFixture db) throws Exception;
}
