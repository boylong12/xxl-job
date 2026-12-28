package com.xxl.job.admin.db;

import com.xxl.job.admin.business.mapper.XxlJobGroupMapper;
import com.xxl.job.admin.business.mapper.XxlJobInfoMapper;
import com.xxl.job.admin.business.mapper.XxlJobLockMapper;
import com.xxl.job.admin.business.mapper.XxlJobLogMapper;
import com.xxl.job.admin.business.model.XxlJobGroup;
import com.xxl.job.admin.business.model.XxlJobInfo;
import com.xxl.job.admin.business.model.XxlJobLog;
import com.xxl.job.admin.business.scheduler.alarm.JobAlarmer;
import com.xxl.job.admin.business.scheduler.complete.JobCompleter;
import com.xxl.job.admin.business.scheduler.config.XxlJobAdminBootstrap;
import com.xxl.job.admin.business.scheduler.thread.JobCompleteHelper;
import com.xxl.job.admin.business.scheduler.thread.JobFailAlarmMonitorHelper;
import com.xxl.job.admin.business.scheduler.thread.JobScheduleHelper;
import com.xxl.job.admin.business.scheduler.thread.JobTriggerPoolHelper;
import com.xxl.job.admin.business.scheduler.trigger.JobTrigger;
import com.xxl.job.admin.business.scheduler.trigger.TriggerTypeEnum;
import com.xxl.job.admin.business.service.impl.XxlJobServiceImpl;
import com.xxl.job.admin.framework.constant.Consts;
import com.xxl.job.core.openapi.admin.dto.CallbackData;
import com.xxl.job.core.openapi.executor.ExecutorBiz;
import com.xxl.job.core.openapi.executor.dto.TriggerRequest;
import com.xxl.sso.core.model.LoginInfo;
import com.xxl.tool.concurrent.CyclicThread;
import com.xxl.tool.response.Response;
import org.junit.jupiter.api.parallel.Isolated;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.invokeMethod;
import static org.springframework.test.util.ReflectionTestUtils.setField;

/**
 * Run individual production polling rounds without starting the Admin background threads.
 *
 * @author zhanghl-e
 * @date 2026-12-28 14:43:50
 */
@Isolated("Temporarily replaces the Admin singleton shared by scheduler workers")
public class ScheduleIT extends DatabaseITSupport {
    private static final int TIMEOUT = 15;
    private static final long DUE = 1_700_000_000_123L;
    private static final LoginInfo OPERATOR = new LoginInfo("0", "test", "scheduler", null,
            List.of(Consts.ADMIN_ROLE), null, -1L, null);

    private DatabaseFixture db;
    private TransactionTemplate transaction;
    private ExecutorService workers;
    private XxlJobAdminBootstrap admin;
    private XxlJobServiceImpl service;
    private XxlJobInfoMapper jobs;
    private XxlJobLockMapper locks;
    private XxlJobLogMapper logs;
    private XxlJobGroup group;

    @Override
    protected void verify(DatabaseFixture db) throws Exception {
        db.initialize();
        this.db = db;
        transaction = new TransactionTemplate(new DataSourceTransactionManager(db.dataSource()));
        transaction.setTimeout(TIMEOUT);
        jobs = db.mapper(XxlJobInfoMapper.class);
        locks = db.mapper(XxlJobLockMapper.class);
        logs = db.mapper(XxlJobLogMapper.class);
        XxlJobGroupMapper groups = db.mapper(XxlJobGroupMapper.class);
        group = new XxlJobGroup();
        group.setAppname("schedule-it");
        group.setName("Schedule IT");
        group.setAddressType(1);
        group.setAddressList("http://executor.invalid/");
        assertEquals(1, groups.save(group));
        service = new XxlJobServiceImpl();
        setField(service, "xxlJobInfoMapper", jobs);
        setField(service, "xxlJobGroupMapper", groups);

        admin = mock(XxlJobAdminBootstrap.class);
        when(admin.getXxlJobInfoMapper()).thenReturn(jobs);
        when(admin.getXxlJobLogMapper()).thenReturn(logs);
        when(admin.getXxlJobLockMapper()).thenReturn(locks);
        when(admin.getScheduleBatchSize()).thenReturn(1);
        workers = Executors.newFixedThreadPool(2);
        XxlJobAdminBootstrap previous = XxlJobAdminBootstrap.getInstance();
        setField(XxlJobAdminBootstrap.class, "adminConfig", admin);
        try {
            verifyLockAndCompetition();
            verifyRollback(false);
            verifyRollback(true);
            verifyConcurrentStop();
            verifyLifecycleAndAlarm(groups);
        } finally {
            workers.shutdownNow();
            try {
                assertTrue(workers.awaitTermination(TIMEOUT, SECONDS), "scheduler workers still running");
            } finally {
                setField(XxlJobAdminBootstrap.class, "adminConfig", previous);
            }
        }
    }

    private int createJob() {
        XxlJobInfo job = new XxlJobInfo();
        job.setJobGroup(group.getId());
        job.setName("schedule");
        job.setAuthor("scheduler");
        job.setScheduleType("FIX_RATE");
        job.setScheduleConf("3600");
        job.setMisfireStrategy("FIRE_ONCE_NOW");
        job.setExecutorRouteStrategy("FIRST");
        job.setExecutorHandler("scheduleHandler");
        job.setExecutorBlockStrategy("SERIAL_EXECUTION");
        job.setExecutorFailRetryCount(1);
        job.setGlueType("BEAN");
        Response<String> added = service.add(job, OPERATOR);
        assertTrue(added.isSuccess(), added.getMsg());
        assertEquals(String.valueOf(job.getId()), added.getData());
        assertEquals(0, jobs.loadById(job.getId()).getTriggerStatus());
        return job.getId();
    }

    private int dueJob() {
        int id = createJob();
        assertTrue(service.start(id, OPERATOR).isSuccess());
        assertEquals(1, db.jdbc().update("UPDATE xxl_job_info SET trigger_next_time=? WHERE id=? AND trigger_status=1", DUE, id));
        return id;
    }

    private boolean round() {
        return invokeMethod(new JobScheduleHelper(), "scheduleOnce", transaction, 100);
    }

    private void verifyLockAndCompetition() throws Exception {
        int id = dueJob();
        JobTriggerPoolHelper pool = mock(JobTriggerPoolHelper.class);
        when(admin.getJobTriggerPoolHelper()).thenReturn(pool);
        XxlJobInfoMapper observed = mock(XxlJobInfoMapper.class, delegatesTo(jobs));
        when(admin.getXxlJobInfoMapper()).thenReturn(observed);

        assertEquals(1, db.jdbc().update("DELETE FROM xxl_job_lock WHERE lock_name='schedule_lock'"));
        assertTrue(assertThrows(IllegalStateException.class, this::round).getMessage().contains("Missing"));
        db.jdbc().execute("ALTER TABLE xxl_job_lock RENAME TO unavailable_lock");
        assertInstanceOf(DataAccessException.class, assertThrows(IllegalStateException.class, this::round).getCause());
        verifyNoInteractions(observed, pool);
        assertEquals(DUE, jobs.loadById(id).getTriggerNextTime());
        db.jdbc().execute("ALTER TABLE unavailable_lock RENAME TO xxl_job_lock");
        db.jdbc().update("INSERT INTO xxl_job_lock (lock_name) VALUES ('schedule_lock')");

        // Both transactions must already have a connection before either can request the lock.
        CyclicBarrier ready = new CyclicBarrier(2);
        Set<Connection> connections = ConcurrentHashMap.newKeySet();
        XxlJobLockMapper competing = mock(XxlJobLockMapper.class);
        when(competing.scheduleLock()).thenAnswer(call -> {
            Connection connection = DataSourceUtils.getConnection(db.dataSource());
            try {
                assertFalse(connection.getAutoCommit());
                connections.add(connection);
                ready.await(TIMEOUT, SECONDS);
                return locks.scheduleLock();
            } finally {
                DataSourceUtils.releaseConnection(connection, db.dataSource());
            }
        });
        when(admin.getXxlJobLockMapper()).thenReturn(competing);
        Future<Boolean> first = workers.submit(this::round);
        Future<Boolean> second = workers.submit(this::round);
        assertNotEquals(first.get(TIMEOUT, SECONDS), second.get(TIMEOUT, SECONDS));
        assertEquals(2, connections.size());
        Mockito.verify(observed, times(2)).scheduleJobQuery(anyLong(), anyInt());
        Mockito.verify(observed).scheduleBatchUpdate(anyList());
        Mockito.verify(pool).trigger(id, TriggerTypeEnum.MISFIRE, -1, null, null, null);
        assertAdvanced(id);
        when(admin.getXxlJobLockMapper()).thenReturn(locks);
        when(admin.getXxlJobInfoMapper()).thenReturn(jobs);
        assertTrue(service.stop(id, OPERATOR).isSuccess());
    }

    private void assertAdvanced(int id) {
        XxlJobInfo job = jobs.loadById(id);
        assertEquals(1, job.getTriggerStatus());
        assertEquals(DUE, job.getTriggerLastTime());
        assertTrue(job.getTriggerNextTime() > System.currentTimeMillis());
    }

    private void verifyRollback(boolean disconnect) throws Exception {
        int first = dueJob();
        int second = dueJob();
        if (!disconnect) {
            // MySQL forbids CHECK constraints on AUTO_INCREMENT columns. Mark the second row by name.
            assertEquals(1, db.jdbc().update("UPDATE xxl_job_info SET name='reject-second' WHERE id=?", second));
            db.jdbc().execute("ALTER TABLE xxl_job_info ADD CONSTRAINT reject_second_batch "
                    + "CHECK (name <> 'reject-second' OR trigger_last_time = 0)");
        }
        XxlJobInfoMapper failing = mock(XxlJobInfoMapper.class, delegatesTo(jobs));
        AtomicInteger batches = new AtomicInteger();
        AtomicBoolean aborted = new AtomicBoolean();
        doAnswer(call -> {
            List<XxlJobInfo> batch = call.getArgument(0);
            assertEquals(1, batch.size());
            if (batches.incrementAndGet() == 2) {
                assertEquals(second, batch.get(0).getId());
                assertAdvanced(first);
                if (disconnect) {
                    Connection connection = DataSourceUtils.getConnection(db.dataSource());
                    try {
                        connection.abort(Runnable::run);
                        aborted.set(true);
                    } finally {
                        DataSourceUtils.releaseConnection(connection, db.dataSource());
                    }
                }
            }
            return jobs.scheduleBatchUpdate(batch);
        }).when(failing).scheduleBatchUpdate(anyList());
        when(admin.getXxlJobInfoMapper()).thenReturn(failing);
        RuntimeException failure = assertThrows(RuntimeException.class, this::round);
        assertEquals(2, batches.get());
        assertEquals(disconnect, aborted.get());
        if (!disconnect) {
            assertTrue(failure.getMessage().contains("batch=2"));
            assertInstanceOf(DataAccessException.class, failure.getCause());
            db.jdbc().execute("ALTER TABLE xxl_job_info DROP CONSTRAINT reject_second_batch");
        }
        for (int id : List.of(first, second)) {
            XxlJobInfo job = jobs.loadById(id);
            assertEquals(0, job.getTriggerLastTime());
            assertEquals(DUE, job.getTriggerNextTime());
        }

        when(admin.getXxlJobInfoMapper()).thenReturn(jobs);
        assertTrue(workers.submit(this::round).get(TIMEOUT, SECONDS), "another node must be able to recover");
        assertAdvanced(first);
        assertAdvanced(second);
        assertTrue(service.stop(first, OPERATOR).isSuccess());
        assertTrue(service.stop(second, OPERATOR).isSuccess());
    }

    private void verifyConcurrentStop() {
        int stopped = dueJob();
        int running = dueJob();
        when(admin.getScheduleBatchSize()).thenReturn(2);
        XxlJobInfoMapper observed = mock(XxlJobInfoMapper.class, delegatesTo(jobs));
        doAnswer(call -> {
            List<XxlJobInfo> batch = call.getArgument(0);
            assertEquals(List.of(stopped, running), batch.stream().map(XxlJobInfo::getId).toList());
            assertTrue(workers.submit(() -> service.stop(stopped, OPERATOR).isSuccess()).get(TIMEOUT, SECONDS));
            int affected = jobs.scheduleBatchUpdate(batch);
            assertEquals(1, affected);
            return affected;
        }).when(observed).scheduleBatchUpdate(anyList());
        when(admin.getXxlJobInfoMapper()).thenReturn(observed);
        assertTrue(round());
        XxlJobInfo job = jobs.loadById(stopped);
        assertEquals(0, job.getTriggerStatus());
        assertEquals(0, job.getTriggerLastTime());
        assertEquals(0, job.getTriggerNextTime());
        assertAdvanced(running);
        when(admin.getXxlJobInfoMapper()).thenReturn(jobs);
        assertTrue(service.stop(running, OPERATOR).isSuccess());
    }

    private void verifyLifecycleAndAlarm(XxlJobGroupMapper groups) throws Exception {
        int id = createJob();
        XxlJobInfo job = jobs.loadById(id);
        job.setName("updated");
        job.setExecutorParam("updated-param");
        assertTrue(service.update(job, OPERATOR).isSuccess());
        assertEquals("updated", jobs.loadById(id).getName());
        assertTrue(service.start(id, OPERATOR).isSuccess());
        assertTrue(jobs.loadById(id).getTriggerNextTime() > System.currentTimeMillis());
        db.jdbc().execute(db.postgres() ? "ALTER TABLE xxl_job_log ALTER COLUMN id RESTART WITH 2147483648"
                : "ALTER TABLE xxl_job_log AUTO_INCREMENT=2147483648");

        JobTrigger trigger = new JobTrigger();
        setField(trigger, "xxlJobInfoMapper", jobs);
        setField(trigger, "xxlJobGroupMapper", groups);
        setField(trigger, "xxlJobLogMapper", logs);
        JobCompleter completer = new JobCompleter();
        setField(completer, "xxlJobInfoMapper", jobs);
        setField(completer, "xxlJobLogMapper", logs);
        when(admin.getJobCompleter()).thenReturn(completer);

        List<TriggerRequest> requests = new CopyOnWriteArrayList<>();
        ExecutorBiz executor = mock(ExecutorBiz.class);
        when(executor.trigger(any())).thenAnswer(call -> {
            requests.add(call.getArgument(0));
            return Response.ofSuccess();
        });
        // Run the real dispatch synchronously; only the remote executor is replaced.
        JobTriggerPoolHelper pool = mock(JobTriggerPoolHelper.class);
        when(admin.getJobTriggerPoolHelper()).thenReturn(pool);
        doAnswer(call -> {
            try (MockedStatic<XxlJobAdminBootstrap> client = mockStatic(XxlJobAdminBootstrap.class, CALLS_REAL_METHODS)) {
                client.when(() -> XxlJobAdminBootstrap.getExecutorBiz(anyString(), any())).thenReturn(executor);
                trigger.trigger(call.getArgument(0), call.getArgument(1), call.getArgument(2),
                        call.getArgument(3), call.getArgument(4), call.getArgument(5));
            }
            return null;
        }).when(pool).trigger(anyInt(), any(), anyInt(), any(), any(), any());
        assertTrue(service.trigger(OPERATOR, id, "manual-param", null).isSuccess());
        assertEquals(1, requests.size());
        TriggerRequest original = requests.get(0);
        assertTrue(original.getLogId() > Integer.MAX_VALUE);
        assertEquals(id, original.getJobId());
        assertEquals(200, logs.load(original.getLogId()).getTriggerCode());
        callback(original, 500, "failed");
        assertEquals(500, logs.load(original.getLogId()).getHandleCode());
        verifyAlarmCompetition(original.getLogId());
        Mockito.verify(pool).trigger(id, TriggerTypeEnum.RETRY, 0, null, "manual-param", null);
        assertEquals(2, requests.size());
        TriggerRequest retry = requests.get(1);
        assertNotEquals(original.getLogId(), retry.getLogId());
        assertEquals(id, retry.getJobId());
        assertEquals("manual-param", retry.getExecutorParams());
        callback(retry, 200, "finished");
        XxlJobLog result = logs.load(retry.getLogId());
        assertEquals(0, result.getExecutorFailRetryCount());
        assertEquals(200, result.getTriggerCode());
        assertEquals(200, result.getHandleCode());
        assertEquals("finished", result.getHandleMsg());
        assertEquals("failed", logs.load(original.getLogId()).getHandleMsg());
        assertTrue(logs.findFailJobLogIds(10).isEmpty());
        assertTrue(service.stop(id, OPERATOR).isSuccess());
        assertEquals(0, jobs.loadById(id).getTriggerStatus());
    }

    private void callback(TriggerRequest request, int code, String message) {
        CallbackData data = new CallbackData(request.getLogId(), request.getLogDateTime(), code, message);
        Response<String> result = invokeMethod(new JobCompleteHelper(), "doCallback", data);
        assertTrue(result.isSuccess(), result.getMsg());
    }

    private void verifyAlarmCompetition(long logId) throws Exception {
        CyclicBarrier candidates = new CyclicBarrier(2);
        AtomicInteger claims = new AtomicInteger();
        XxlJobLogMapper competing = mock(XxlJobLogMapper.class, delegatesTo(logs));
        assertEquals(List.of(logId), logs.findFailJobLogIds(10));
        // Each candidate holds its own connection, but the claim commits before retry/notification.
        doAnswer(call -> transaction.execute(status -> {
            try {
                candidates.await(TIMEOUT, SECONDS);
            } catch (Exception e) {
                throw new AssertionError("Both monitors must contend for the same failed log", e);
            }
            int claimed = logs.updateAlarmStatus(logId, 0, -1);
            claims.addAndGet(claimed);
            return claimed;
        })).when(competing).updateAlarmStatus(logId, 0, -1);
        when(admin.getXxlJobLogMapper()).thenReturn(competing);
        JobAlarmer alarm = mock(JobAlarmer.class);
        when(alarm.alarm(any(), any())).thenReturn(true);
        when(admin.getJobAlarmer()).thenReturn(alarm);

        // Capture the monitor's real runnable so child failures propagate through Future.get.
        List<Runnable> rounds = new ArrayList<>();
        try (MockedConstruction<CyclicThread> ignored = mockConstruction(CyclicThread.class,
                (thread, context) -> rounds.add((Runnable) context.arguments().get(2)))) {
            new JobFailAlarmMonitorHelper().start();
            new JobFailAlarmMonitorHelper().start();
        }
        Future<?> first = workers.submit(rounds.get(0));
        Future<?> second = workers.submit(rounds.get(1));
        first.get(TIMEOUT, SECONDS);
        second.get(TIMEOUT, SECONDS);
        assertEquals(1, claims.get());
        Mockito.verify(competing, times(2)).updateAlarmStatus(logId, 0, -1);
        Mockito.verify(alarm).alarm(any(), any());
        assertEquals(2, logs.load(logId).getAlarmStatus());
    }
}
