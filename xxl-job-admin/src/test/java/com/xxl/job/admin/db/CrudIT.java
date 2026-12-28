package com.xxl.job.admin.db;

import com.xxl.job.admin.business.controller.JobGroupController;
import com.xxl.job.admin.business.mapper.XxlJobGroupMapper;
import com.xxl.job.admin.business.mapper.XxlJobInfoMapper;
import com.xxl.job.admin.business.mapper.XxlJobLogGlueMapper;
import com.xxl.job.admin.business.mapper.XxlJobLogMapper;
import com.xxl.job.admin.business.model.XxlJobGroup;
import com.xxl.job.admin.business.model.XxlJobInfo;
import com.xxl.job.admin.business.model.XxlJobLog;
import com.xxl.job.admin.business.model.XxlJobLogGlue;
import com.xxl.job.admin.business.scheduler.complete.JobCompleter;
import com.xxl.job.admin.business.scheduler.config.XxlJobAdminBootstrap;
import com.xxl.job.admin.business.scheduler.openapi.OpenApiController;
import com.xxl.job.admin.business.scheduler.openapi.impl.AdminBizImpl;
import com.xxl.job.admin.business.scheduler.thread.JobCompleteHelper;
import com.xxl.job.admin.business.scheduler.thread.JobRegistryHelper;
import com.xxl.job.admin.business.scheduler.trigger.JobTrigger;
import com.xxl.job.admin.business.scheduler.trigger.TriggerTypeEnum;
import com.xxl.job.admin.framework.controller.JobUserController;
import com.xxl.job.admin.framework.controller.LoginController;
import com.xxl.job.admin.framework.mapper.XxlJobUserMapper;
import com.xxl.job.admin.framework.model.XxlJobUser;
import com.xxl.job.admin.framework.util.I18nUtil;
import com.xxl.job.core.openapi.admin.dto.CallbackData;
import com.xxl.job.core.openapi.admin.dto.CallbackRequest;
import com.xxl.job.core.openapi.executor.ExecutorBiz;
import com.xxl.job.core.openapi.executor.dto.TriggerRequest;
import com.xxl.sso.core.helper.XxlSsoHelper;
import com.xxl.sso.core.model.LoginInfo;
import com.xxl.tool.json.GsonTool;
import com.xxl.tool.response.Response;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

/**
 * 验证双库的业务标识、分页、生成键、调度回调与版本保留。
 *
 * @author zhanghl-e
 * @date 2026-12-28 14:44:13
 */
class CrudIT extends DatabaseITSupport {

    private static final String ADDRESS = "http://localhost:9999/WorkerA";
    private static final Date BEFORE = new Date(1_700_000_000_000L);
    private static final Date BOUNDARY = new Date(BEFORE.getTime() + 1000);
    private static final Date AFTER = new Date(BOUNDARY.getTime() + 1000);

    @Override
    protected void verify(DatabaseFixture db) throws Exception {
        db.initialize();
        var users = db.mapper(XxlJobUserMapper.class);
        var groups = db.mapper(XxlJobGroupMapper.class);
        var jobs = db.mapper(XxlJobInfoMapper.class);
        var logs = db.mapper(XxlJobLogMapper.class);
        verifyUsers(users);
        var group = verifyGroups(groups);
        verifyConcurrentInserts(users, groups);
        var other = addJob(jobs, group.getId(), "OtherHandler");
        var job = verifyJobs(jobs, group.getId());
        verifyGlue(db.mapper(XxlJobLogGlueMapper.class), job.getId(), other.getId());
        verifyDispatch(db, group, job, logs);
        verifyLogCleanup(logs, other, job);
    }

    private static XxlJobUser user(String name) {
        var user = new XxlJobUser();
        user.setUsername(name);
        user.setPassword("MixedPass");
        return user;
    }

    private static void verifyUsers(XxlJobUserMapper users) {
        var controller = new JobUserController();
        setField(controller, "xxlJobUserMapper", users);
        var first = user("  CRudUserA  ");
        assertThat(controller.insert(first).isSuccess()).isTrue();
        assertThat(first.getId()).isPositive();
        assertThat(users.loadById(first.getId()).getUsername()).isEqualTo("crudusera");
        assertThat(users.loadByUserName("CrudUSERa").getId()).isEqualTo(first.getId());
        assertThat(controller.insert(user("ADMIN")).isSuccess()).isFalse();
        assertThatThrownBy(() -> users.save(user("CRUDUSERA"))).isInstanceOf(DuplicateKeyException.class);

        var login = new LoginController();
        setField(login, "xxlJobUserMapper", users);
        var response = new MockHttpServletResponse();
        // 仅替换登录态存储；账号查找及密码校验走真实登录路径。
        try (var sso = mockStatic(XxlSsoHelper.class)) {
            sso.when(() -> XxlSsoHelper.loginWithCookie(any(LoginInfo.class), same(response), eq(false)))
                    .thenReturn(Response.ofSuccess());
            assertThat(login.doLogin(null, response, "Admin", "123456", null).isSuccess()).isTrue();
            var info = ArgumentCaptor.forClass(LoginInfo.class);
            sso.verify(() -> XxlSsoHelper.loginWithCookie(info.capture(), same(response), eq(false)));
            assertThat(info.getValue().getUserId()).isEqualTo(String.valueOf(users.loadByUserName("admin").getId()));
            assertThat(login.doLogin(null, response, "CrudUserA", "mixedpass", null).isSuccess()).isFalse();
            assertThat(login.doLogin(null, response, "CrudUserA", "MixedPass", null).isSuccess()).isTrue();
        }

        var legacy = user("CrudUserB");
        users.save(legacy);
        assertThat(controller.insert(user("CrudUserC")).isSuccess()).isTrue();
        var admin = user("CrudUserD");
        admin.setRole(1);
        assertThat(controller.insert(admin).isSuccess()).isTrue();
        assertThat(users.pageListCount(0, 2, "rUDuSe", 0)).isEqualTo(3);
        assertPages(offset -> users.pageList(offset, 2, "rUDuSe", 0).stream().map(XxlJobUser::getUsername).toList(),
                List.of("crudusera", "CrudUserB", "cruduserc"));
        assertThat(users.updateToken(legacy.getId(), "MixedToken")).isOne();
        assertThat(users.loadByUserName("cruduserb").getToken()).isEqualTo("MixedToken");
        assertThat(users.loadById(legacy.getId()).getUsername()).isEqualTo("CrudUserB");
    }

    private static XxlJobGroup group(String appname) {
        var group = new XxlJobGroup();
        group.setAppname(appname);
        group.setName("CrudWorker");
        group.setAddressType(1);
        group.setAddressList(ADDRESS);
        group.setAccessToken("MixedToken");
        return group;
    }

    private static XxlJobGroup verifyGroups(XxlJobGroupMapper groups) {
        var controller = new JobGroupController();
        controller.xxlJobGroupMapper = groups;
        for (String invalid : List.of("Upper", "1abc", "bad_name", "abc", "a".repeat(65))) {
            assertThat(controller.insert(group(invalid)).isSuccess()).as(invalid).isFalse();
        }
        var legacy = group("Crud-App2");
        assertThat(groups.save(legacy)).isOne();
        assertThat(legacy.getId()).isPositive();
        assertThat(groups.loadByAppname("CRUD-APP2").getId()).isEqualTo(legacy.getId());
        assertThat(controller.insert(group("crud-app2")).isSuccess()).isFalse();
        assertThatThrownBy(() -> groups.save(group("crud-app2"))).isInstanceOf(DuplicateKeyException.class);
        var edit = groups.load(legacy.getId());
        edit.setAppname("crud-app2");
        edit.setName("CrudWorkerEdited");
        assertThat(controller.update(edit).isSuccess()).isTrue();
        var stored = groups.load(legacy.getId());
        assertThat(stored.getAppname()).isEqualTo("Crud-App2");
        assertThat(stored.getName()).isEqualTo("CrudWorkerEdited");
        assertThat(stored.getAccessToken()).isEqualTo("MixedToken");
        assertThat(stored.getAddressList()).isEqualTo(ADDRESS);
        assertThat(controller.insert(group("crud-app3")).isSuccess()).isTrue();
        assertThat(controller.insert(group("crud-app1")).isSuccess()).isTrue();
        var excluded = group("crud-app4");
        excluded.setName("Other");
        assertThat(controller.insert(excluded).isSuccess()).isTrue();
        assertThat(groups.pageListCount(0, 2, "RuD-A", "wORK")).isEqualTo(3);
        assertPages(offset -> groups.pageList(offset, 2, "RuD-A", "wORK").stream().map(XxlJobGroup::getAppname).toList(),
                List.of("crud-app1", "Crud-App2", "crud-app3"));
        return stored;
    }

    private static <T> void assertPages(IntFunction<List<T>> page, List<T> expected) {
        assertThat(page.apply(0)).isEqualTo(expected.subList(0, 2));
        assertThat(page.apply(2)).isEqualTo(expected.subList(2, 3));
        assertThat(page.apply(4)).isEmpty();
    }

    private static void verifyConcurrentInserts(XxlJobUserMapper users, XxlJobGroupMapper groups) throws Exception {
        // 屏障放在查重之后、真实 INSERT 之前，确保验证数据库唯一冲突的处理分支。
        var barrier = new CyclicBarrier(2);
        var userMapper = mock(XxlJobUserMapper.class, delegatesTo(users));
        doAnswer(call -> {
            barrier.await(10, TimeUnit.SECONDS);
            return users.save(call.getArgument(0));
        }).when(userMapper).save(any());
        var userController = new JobUserController();
        setField(userController, "xxlJobUserMapper", userMapper);
        assertRace(() -> userController.insert(user("NewUser")), () -> userController.insert(user("NEWUSER")),
                "user_username_repeat");
        assertThat(users.pageListCount(0, 10, "newuser", -1)).isOne();

        var groupMapper = mock(XxlJobGroupMapper.class, delegatesTo(groups));
        doAnswer(call -> {
            barrier.await(10, TimeUnit.SECONDS);
            return groups.save(call.getArgument(0));
        }).when(groupMapper).save(any());
        var groupController = new JobGroupController();
        groupController.xxlJobGroupMapper = groupMapper;
        assertRace(() -> groupController.insert(group("new-group")), () -> groupController.insert(group("new-group")),
                "AppName system_repeat");
        assertThat(groups.pageListCount(0, 10, "NEW-GROUP", null)).isOne();
    }

    private static void assertRace(Callable<Response<String>> first, Callable<Response<String>> second,
                                   String duplicate) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> insertResult(first));
            var b = pool.submit(() -> insertResult(second));
            assertThat(List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("ok", duplicate);
        } finally {
            pool.shutdownNow();
        }
    }

    private static String insertResult(Callable<Response<String>> insert) throws Exception {
        try (var i18n = mockStatic(I18nUtil.class)) {
            i18n.when(() -> I18nUtil.getString(anyString())).thenAnswer(call -> call.getArgument(0));
            var result = insert.call();
            return result.isSuccess() ? "ok" : result.getMsg();
        }
    }

    private static XxlJobInfo addJob(XxlJobInfoMapper jobs, int group, String handler) {
        var job = new XxlJobInfo();
        job.setJobGroup(group);
        job.setName("CrudTask");
        job.setAuthor("Alice");
        job.setExecutorHandler(handler);
        job.setExecutorRouteStrategy("FIRST");
        job.setExecutorBlockStrategy("SERIAL_EXECUTION");
        job.setScheduleType("NONE");
        job.setMisfireStrategy("DO_NOTHING");
        job.setGlueType("BEAN");
        job.setGlueUpdatetime(BOUNDARY);
        assertThat(jobs.save(job)).isOne();
        assertThat(job.getId()).isPositive();
        assertThat(jobs.loadById(job.getId()).getExecutorHandler()).isEqualTo(handler);
        return job;
    }

    private static XxlJobInfo verifyJobs(XxlJobInfoMapper jobs, int group) {
        var first = addJob(jobs, group, "DemoHandler");
        var second = addJob(jobs, group, "DEMOHANDLER");
        var third = addJob(jobs, group, "demohandler");
        var excluded = addJob(jobs, group, "DemoHandler");
        excluded.setAuthor("Bob");
        assertThat(jobs.update(excluded)).isOne();
        assertThat(jobs.pageListCount(0, 2, group, 0, "dTAS", "DemoHandler", "LIC")).isEqualTo(3);
        assertPages(offset -> jobs.pageList(offset, 2, group, 0, "dTAS", "dEMOhANDLER", "LIC")
                        .stream().map(XxlJobInfo::getId).toList(),
                List.of(third.getId(), second.getId(), first.getId()));
        assertThat(jobs.delete(excluded.getId())).isOne();
        assertThat(jobs.loadById(excluded.getId())).isNull();
        return first;
    }

    private static int addGlue(XxlJobLogGlueMapper glue, int jobId, Date time) {
        var version = new XxlJobLogGlue();
        version.setJobId(jobId);
        version.setGlueType("GLUE_GROOVY");
        version.setGlueSource("return 'MixedCase';");
        version.setGlueRemark("revision");
        version.setUpdateTime(time);
        assertThat(glue.save(version)).isOne();
        assertThat(version.getId()).isPositive();
        return version.getId();
    }

    private static void verifyGlue(XxlJobLogGlueMapper glue, int job, int other) {
        int latest = addGlue(glue, job, AFTER);
        addGlue(glue, job, BOUNDARY);
        int tied = addGlue(glue, job, BOUNDARY);
        addGlue(glue, job, BEFORE);
        addGlue(glue, job, null);
        int untouched = addGlue(glue, other, AFTER);
        assertThat(glue.removeOld(job, 2)).isEqualTo(3);
        var kept = glue.findByJobId(job);
        assertThat(kept).extracting(XxlJobLogGlue::getId).containsExactlyInAnyOrder(latest, tied);
        assertThat(kept).extracting(XxlJobLogGlue::getGlueSource).containsOnly("return 'MixedCase';");
        assertThat(glue.findByJobId(other)).extracting(XxlJobLogGlue::getId).containsExactly(untouched);
    }

    private static void verifyDispatch(DatabaseFixture db, XxlJobGroup group, XxlJobInfo job,
                                       XxlJobLogMapper logs) throws Exception {
        db.jdbc().execute(db.postgres()
                ? "ALTER TABLE xxl_job_log ALTER COLUMN id RESTART WITH 2147483648"
                : "ALTER TABLE xxl_job_log AUTO_INCREMENT = 2147483648");
        long previous = addLog(logs, job, BEFORE, 0);
        var trigger = new JobTrigger();
        setField(trigger, "xxlJobInfoMapper", db.mapper(XxlJobInfoMapper.class));
        setField(trigger, "xxlJobGroupMapper", db.mapper(XxlJobGroupMapper.class));
        setField(trigger, "xxlJobLogMapper", logs);
        var completer = new JobCompleter();
        setField(completer, "xxlJobInfoMapper", db.mapper(XxlJobInfoMapper.class));
        setField(completer, "xxlJobLogMapper", logs);
        var registry = new JobRegistryHelper();
        setField(registry, "appname2GroupCache", Map.of(group.getAppname(), group));
        var completion = new JobCompleteHelper();
        // 回调在当前线程同步执行，避免启动后台轮询或等待异步线程。
        var inline = mock(ThreadPoolExecutor.class);
        doAnswer(call -> {
            call.<Runnable>getArgument(0).run();
            return null;
        }).when(inline).execute(any(Runnable.class));
        setField(completion, "callbackThreadPool", inline);
        var bootstrap = mock(XxlJobAdminBootstrap.class);
        when(bootstrap.getJobRegistryHelper()).thenReturn(registry);
        when(bootstrap.getJobCompleteHelper()).thenReturn(completion);
        when(bootstrap.getJobCompleter()).thenReturn(completer);
        when(bootstrap.getXxlJobLogMapper()).thenReturn(logs);
        var executor = mock(ExecutorBiz.class);
        when(executor.trigger(any())).thenReturn(Response.ofSuccess());
        var api = new OpenApiController();
        setField(api, "adminBiz", new AdminBizImpl());
        try (var config = mockStatic(XxlJobAdminBootstrap.class)) {
            config.when(XxlJobAdminBootstrap::getInstance).thenReturn(bootstrap);
            config.when(() -> XxlJobAdminBootstrap.getExecutorBiz(eq(ADDRESS), any(XxlJobGroup.class)))
                    .thenReturn(executor);
            trigger.trigger(job.getId(), TriggerTypeEnum.MANUAL, 0, null, null, null);
            var captured = ArgumentCaptor.forClass(TriggerRequest.class);
            Mockito.verify(executor).trigger(captured.capture());
            var sent = captured.getValue();
            assertThat(sent.getJobId()).isEqualTo(job.getId());
            assertThat(sent.getLogId()).isGreaterThan(previous);
            var pending = logs.load(sent.getLogId());
            assertThat(pending.getTriggerCode()).isEqualTo(200);
            assertThat(pending.getExecutorAddress()).isEqualTo(ADDRESS);
            assertThat(pending.getExecutorHandler()).isEqualTo(job.getExecutorHandler());
            var callback = new CallbackData(sent.getLogId(), sent.getLogDateTime(), 200, "completed");
            var body = GsonTool.toJson(new CallbackRequest(List.of(callback)));
            var request = new MockHttpServletRequest("POST", "/api/callback");
            assertThat(((Response<?>) api.api(request, "callback", "mixedtoken", "Crud-App2", body)).isSuccess()).isFalse();
            assertThat(((Response<?>) api.api(request, "callback", "MixedToken", "crud-app2", body)).isSuccess()).isFalse();
            assertThat(logs.load(sent.getLogId()).getHandleCode()).isZero();
            assertThat(((Response<?>) api.api(request, "callback", "MixedToken", "Crud-App2", body)).isSuccess()).isTrue();
            var done = logs.load(sent.getLogId());
            assertThat(done.getJobId()).isEqualTo(job.getId());
            assertThat(done.getTriggerCode()).isEqualTo(200);
            assertThat(done.getHandleCode()).isEqualTo(200);
            assertThat(done.getHandleMsg()).isEqualTo("completed");
            assertThat(done.getAlarmStatus()).isOne();
            assertThat(logs.load(previous).getHandleCode()).isZero();
            assertThat(logs.load(previous).getExecutorAddress()).isNull();
        }
    }

    private static long addLog(XxlJobLogMapper logs, XxlJobInfo job, Date time, int code) {
        var log = new XxlJobLog();
        log.setJobId(job.getId());
        log.setJobGroup(job.getJobGroup());
        log.setTriggerTime(time);
        log.setTriggerCode(200);
        log.setHandleCode(code);
        assertThat(logs.save(log)).isOne();
        assertThat(log.getId()).isGreaterThan(Integer.MAX_VALUE);
        return log.getId();
    }

    private static void verifyLogCleanup(XxlJobLogMapper logs, XxlJobInfo target, XxlJobInfo other) {
        int group = target.getJobGroup();
        int job = target.getId();
        long untouched = addLog(logs, other, BEFORE, 200);
        long latest = addLog(logs, target, AFTER, 0);
        long old = addLog(logs, target, BEFORE, 500);
        long at = addLog(logs, target, BOUNDARY, 200);
        long a = addLog(logs, target, AFTER, 200);
        long b = addLog(logs, target, AFTER, 200);
        long missing = addLog(logs, target, null, 200);
        assertThat(logs.pageListCount(0, 2, group, job, BOUNDARY, AFTER, 1)).isEqualTo(3);
        assertPages(offset -> logs.pageList(offset, 2, group, job, BOUNDARY, AFTER, 1)
                .stream().map(XxlJobLog::getId).toList(), List.of(b, a, at));
        assertThat(logs.pageList(0, 2, group, job, null, null, 2)).extracting(XxlJobLog::getId).containsExactly(old);
        assertThat(logs.pageList(0, 2, group, job, null, null, 3)).extracting(XxlJobLog::getId).containsExactly(latest);
        var byTime = logs.findClearLogIds(group, job, BOUNDARY, 0, 10);
        assertThat(byTime).containsExactly(old, at);
        assertThat(logs.clearLog(byTime)).isEqualTo(2);
        for (long expected : List.of(latest, missing)) {
            var batch = logs.findClearLogIds(group, job, null, 2, 1);
            assertThat(batch).containsExactly(expected);
            assertThat(logs.clearLog(batch)).isOne();
        }
        assertThat(logs.findClearLogIds(group, job, null, 2, 1)).isEmpty();
        assertThat(logs.pageList(0, 10, group, job, null, null, 0)).extracting(XxlJobLog::getId).containsExactly(b, a);
        assertThat(logs.load(untouched).getJobId()).isEqualTo(other.getId());
    }
}
