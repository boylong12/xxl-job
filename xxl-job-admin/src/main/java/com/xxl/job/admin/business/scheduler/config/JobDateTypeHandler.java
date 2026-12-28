package com.xxl.job.admin.business.scheduler.config;

import org.apache.ibatis.type.DateTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedTypes;
import org.springframework.stereotype.Component;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Date;

/**
 * Bind wall-clock dates at whole seconds so rounding cannot move an event to tomorrow.
 * Epoch-millisecond scheduling fields are longs and do not use this handler.
 *
 * @author zhanghl-e
 * @date 2026-12-28 14:49:08
 */
@Component
@MappedTypes(Date.class)
public class JobDateTypeHandler extends DateTypeHandler {
    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, Date value, JdbcType jdbcType) throws SQLException {
        Timestamp timestamp = new Timestamp(value.getTime());
        timestamp.setNanos(0);
        ps.setTimestamp(i, timestamp);
    }
}
