package com.xxl.job.admin.db;

import com.xxl.job.admin.business.scheduler.config.JobDatabaseIdProvider;
import com.xxl.job.admin.business.scheduler.config.JobDateTypeHandler;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.util.Objects;

/**
 * Use production scripts and mappings without starting the background scheduler.
 *
 * @author zhanghl-e
 * @date 2026-12-28 14:49:08
 */
final class DatabaseFixture {
    private final DriverManagerDataSource source;
    private final JdbcTemplate jdbc;
    private final boolean postgres;
    private SqlSessionTemplate session;

    DatabaseFixture(String url, String username, String password, boolean postgres) {
        this.source = new DriverManagerDataSource(url, username, password);
        this.jdbc = new JdbcTemplate(source);
        this.postgres = postgres;
    }

    void initialize() {
        runScript(source, postgres ? "db/tables_xxl_job_postgresql.sql" : "db/tables_xxl_job.sql");
    }

    void runScript(DataSource target, String resource) {
        var populator = new ResourceDatabasePopulator(new ClassPathResource(resource));
        populator.setSqlScriptEncoding("UTF-8");
        populator.execute(target);
    }

    synchronized <T> T mapper(Class<T> type) throws Exception {
        if (session == null) {
            var factory = new SqlSessionFactoryBean();
            factory.setDataSource(source);
            factory.setDatabaseIdProvider(new JobDatabaseIdProvider());
            factory.setTypeHandlers(new JobDateTypeHandler());
            factory.setMapperLocations(new PathMatchingResourcePatternResolver()
                    .getResources("classpath:/mapper/**/*Mapper.xml"));
            session = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()));
        }
        return session.getMapper(type);
    }

    DataSource dataSource() { return source; }
    JdbcTemplate jdbc() { return jdbc; }
    boolean postgres() { return postgres; }
    String url() { return source.getUrl(); }
    String username() { return source.getUsername(); }
    String password() { return source.getPassword(); }
}
