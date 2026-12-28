package com.xxl.job.admin.db;

import com.xxl.job.admin.business.mapper.XxlJobLogMapper;
import com.xxl.job.admin.business.mapper.XxlJobLogReportMapper;
import com.xxl.job.admin.business.mapper.XxlJobRegistryMapper;
import com.xxl.job.admin.business.model.XxlJobLog;
import com.xxl.job.admin.business.model.dto.LogReportCounts;
import com.xxl.job.admin.business.scheduler.config.JobDatabaseChecker;
import org.junit.jupiter.api.parallel.Isolated;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Date;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Registration and daily reports use the same business clock on both databases.
 *
 * @author zhanghl-e
 * @date 2026-12-28 14:51:38
 */
@Isolated
class RegistryReportIT extends DatabaseITSupport {
    @Override
    protected void verify(DatabaseFixture db) throws Exception {
        db.initialize();
        checkRegistry(db);
        TimeZone initial = TimeZone.getDefault();
        try {
            for (String zone : List.of("Asia/Shanghai", "America/New_York")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone));
                JobDatabaseChecker.check(db.dataSource());
                checkReport(db, zone.equals("Asia/Shanghai") ? LocalDate.of(2026, 1, 1) : LocalDate.of(2026, 3, 8));
            }
        } finally {
            TimeZone.setDefault(initial);
        }
    }

    private void checkRegistry(DatabaseFixture db) throws Exception {
        db.jdbc().execute(db.postgres() ? "ALTER TABLE xxl_job_registry ALTER COLUMN id RESTART WITH 2147483648"
                : "ALTER TABLE xxl_job_registry AUTO_INCREMENT = 2147483648");
        var mapper = db.mapper(XxlJobRegistryMapper.class);
        Date cutoff = new Date(1_800_000_000_000L);
        Date before = new Date(cutoff.getTime() - 1000);
        Date after = new Date(cutoff.getTime() + 1000);
        race(() -> mapper.registrySaveOrUpdate("EXECUTOR", "sample", "renew", before));
        mapper.registrySaveOrUpdate("EXECUTOR", "sample", "expired", before);
        mapper.registrySaveOrUpdate("EXECUTOR", "sample", "boundary", cutoff);
        var ids = mapper.findDead(cutoff);
        assertThat(ids).hasSize(2).allMatch(id -> id > Integer.MAX_VALUE);
        assertThat(mapper.findAll(cutoff)).extracting("registryValue").containsExactly("boundary");
        mapper.registrySaveOrUpdate("EXECUTOR", "sample", "renew", after);
        assertThat(mapper.removeDead(ids, cutoff)).isOne();
        assertThat(mapper.findDead(cutoff)).isEmpty();
        assertThat(mapper.findAll(cutoff)).extracting("registryValue").containsExactlyInAnyOrder("renew", "boundary");
        assertThat(mapper.registryDelete("EXECUTOR", "sample", "renew")).isOne();
        assertThat(mapper.findAll(cutoff)).extracting("registryValue").containsExactly("boundary");
    }

    private void checkReport(DatabaseFixture db, LocalDate day) throws Exception {
        var logs = db.mapper(XxlJobLogMapper.class);
        var reports = db.mapper(XxlJobLogReportMapper.class);
        ZoneId zone = ZoneId.systemDefault();
        Date start = Date.from(day.atStartOfDay(zone).toInstant());
        Date end = Date.from(day.plusDays(1).atStartOfDay(zone).toInstant());
        assertThat(logs.findLogReport(start, end)).isEqualTo(new LogReportCounts(0, 0, 0));
        add(logs, start, 0);
        add(logs, new Date(start.getTime() + 1000), 500);
        long last = add(logs, new Date(end.getTime() - 1), 200);
        add(logs, end, 200);
        assertThat(logs.load(last).getTriggerTime().getTime()).isEqualTo(end.getTime() - 1000);
        var counts = logs.findLogReport(start, end);
        assertThat(counts).isEqualTo(new LogReportCounts(3, 1, 1));
        race(() -> reports.saveOrUpdate(counts.forDay(start)));
        assertThat(reports.queryLogReport(start, start)).singleElement()
                .extracting("runningCount", "sucCount", "failCount").containsExactly(1, 1, 1);
        add(logs, start, 200);
        reports.saveOrUpdate(logs.findLogReport(start, end).forDay(start));
        assertThat(reports.queryLogReportTotal()).extracting("runningCount", "sucCount", "failCount")
                .containsExactly(1, 2, 1);
        db.jdbc().update("DELETE FROM xxl_job_log_report");
        db.jdbc().update("DELETE FROM xxl_job_log");
    }

    private static long add(XxlJobLogMapper logs, Date time, int code) {
        XxlJobLog log = new XxlJobLog();
        log.setTriggerTime(time);
        log.setTriggerCode(200);
        log.setHandleCode(code);
        logs.save(log);
        return log.getId();
    }

    private static void race(Runnable update) throws Exception {
        var pool = Executors.newFixedThreadPool(4);
        var barrier = new CyclicBarrier(4);
        try {
            var results = IntStream.range(0, 4).mapToObj(i -> pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                update.run();
                return null;
            })).toList();
            for (Future<?> result : results) {
                result.get(20, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
