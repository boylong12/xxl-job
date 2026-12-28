package com.xxl.job.admin.business.scheduler.config;

import org.apache.ibatis.mapping.DatabaseIdProvider;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;

/**
 * MyBatis 和启动检查共用实际 JDBC 连接的数据库识别规则。
 *
 * @author zhanghl-e
 * @date 2026-12-28 14:42:27
 */
@Component
public class JobDatabaseIdProvider implements DatabaseIdProvider {

    @Override
    public String getDatabaseId(DataSource dataSource) {
        try (Connection connection = connect(dataSource)) {
            return identify(connection.getMetaData());
        } catch (SQLException e) {
            throw failure("Cannot identify XXL-JOB database", e);
        }
    }

    static String identify(DatabaseMetaData metadata) throws SQLException {
        String product = metadata.getDatabaseProductName();
        if ("MySQL".equals(product)) {
            return "mysql";
        }
        if ("PostgreSQL".equals(product)) {
            return "postgresql";
        }
        throw new IllegalStateException("Unsupported XXL-JOB database: " + product
                + ". Configure a MySQL or PostgreSQL data source.");
    }

    static Connection connect(DataSource dataSource) {
        try {
            return dataSource.getConnection();
        } catch (SQLException | RuntimeException e) {
            throw failure("Cannot connect to XXL-JOB database; check driver, connectivity and credentials", e);
        }
    }

    // Driver and pool exception messages can include the entire JDBC URL.
    static IllegalStateException failure(String message, Exception e) {
        String detail = e instanceof SQLException sql
                ? "SQLState=" + sql.getSQLState() + ", errorCode=" + sql.getErrorCode()
                : e.getClass().getSimpleName();
        return new IllegalStateException(message + " (" + detail + ")");
    }
}
