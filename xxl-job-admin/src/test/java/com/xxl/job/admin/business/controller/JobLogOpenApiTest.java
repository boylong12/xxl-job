package com.xxl.job.admin.business.controller;

import com.xxl.job.admin.business.mapper.XxlJobGroupMapper;
import com.xxl.job.admin.business.mapper.XxlJobLogMapper;
import com.xxl.job.admin.business.model.XxlJobGroup;
import com.xxl.job.admin.business.model.XxlJobLog;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.xxl.job.core.constant.Const;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 调度日志 OpenAPI 与页面 /joblog/pageList 的查询口径对照。
 *
 * @author zhanghl-e
 * @date 2026-12-30 16:22:59
 */
public class JobLogOpenApiTest extends AbstractSpringMvcTest {

    @Resource
    private XxlJobGroupMapper xxlJobGroupMapper;
    @Resource
    private XxlJobLogMapper xxlJobLogMapper;

    private jakarta.servlet.http.Cookie cookie;
    private XxlJobGroup jobGroup;
    private final List<Integer> jobIds = new ArrayList<>();

    @BeforeEach
    public void login() throws Exception {
        MvcResult ret = mockMvc.perform(
                post("/auth/doLogin")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("userName", "admin")
                        .param("password", "123456")
        ).andReturn();
        cookie = ret.getResponse().getCookie(com.xxl.sso.core.constant.Const.XXL_SSO_TOKEN);
        assertNotNull(cookie);
        jobGroup = xxlJobGroupMapper.findAll().get(0);
    }

    @AfterEach
    public void cleanup() {
        for (Integer jobId : jobIds) {
            xxlJobLogMapper.delete(jobId);
        }
    }

    @Test
    public void rejectInvalidOpenApiRequest() throws Exception {
        MvcResult missingToken = mockMvc.perform(
                post("/api/pageJobLog")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jobGroup\":1,\"jobId\":0,\"logStatus\":-1,\"filterTime\":\"\"}")
        ).andReturn();
        assertFailLike(missingToken, "accessToken or appname is empty");

        MvcResult wrongToken = mockMvc.perform(
                post("/api/pageJobLog")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(Const.XXL_JOB_ACCESS_TOKEN, "wrong-token")
                        .header(Const.XXL_JOB_APPNAME, jobGroup.getAppname())
                        .content("{\"jobGroup\":1,\"jobId\":0,\"logStatus\":-1,\"filterTime\":\"\"}")
        ).andReturn();
        assertFailLike(wrongToken, "accessToken or appname invalid");

        MvcResult wrongMethod = mockMvc.perform(
                get("/api/pageJobLog")
                        .header(Const.XXL_JOB_ACCESS_TOKEN, jobGroup.getAccessToken())
                        .header(Const.XXL_JOB_APPNAME, jobGroup.getAppname())
        ).andReturn();
        assertFailLike(wrongMethod, "HttpMethod not support");

        MvcResult emptyBody = mockMvc.perform(
                post("/api/pageJobLog")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(Const.XXL_JOB_ACCESS_TOKEN, jobGroup.getAccessToken())
                        .header(Const.XXL_JOB_APPNAME, jobGroup.getAppname())
        ).andReturn();
        assertFailLike(emptyBody, "requestBody empty");
    }

    @Test
    public void pageJobLogMatchesPageList() throws Exception {
        int jobId = nextJobId();
        int otherJobId = nextJobId();
        Date inside = at(2026, Calendar.DECEMBER, 30, 10, 0, 0);
        Date outside = at(2026, Calendar.DECEMBER, 1, 10, 0, 0);
        String filterTime = "2026-12-23 00:00:00 - 2026-12-30 23:59:59";

        saveLog(jobGroup.getId(), jobId, inside, 200, 200, "trigger-ok", "handle-ok");
        saveLog(jobGroup.getId(), jobId, inside, 500, 0, "trigger-fail", null);
        saveLog(jobGroup.getId(), jobId, inside, 200, 0, "trigger-running", null);
        saveLog(jobGroup.getId(), jobId, outside, 200, 500, "trigger-outside", "handle-fail");
        saveLog(jobGroup.getId(), otherJobId, inside, 200, 200, "other-job", "other-handle");
        saveLog(jobGroup.getId() + 100000, jobId, inside, 200, 200, "other-group", "other-group-handle");

        assertSamePage(jobGroup.getId(), jobId, -1, filterTime, 0, 10);
        assertSamePage(jobGroup.getId(), 0, -1, filterTime, 0, 10);
        assertSamePage(jobGroup.getId(), jobId, 1, filterTime, 0, 10);
        assertSamePage(jobGroup.getId(), jobId, 2, filterTime, 0, 10);
        assertSamePage(jobGroup.getId(), jobId, 3, filterTime, 0, 10);
        assertSamePage(jobGroup.getId(), jobId, -1, "", 0, 10);
        assertSamePage(jobGroup.getId(), jobId, -1, "bad-time", 0, 10);

        JsonObject firstPage = openApi(jobGroup.getId(), jobId, -1, "", null, 1);
        JsonObject secondPage = openApi(jobGroup.getId(), jobId, -1, "", 1, 1);
        assertEquals(pageList(jobGroup.getId(), jobId, -1, "", 0, 1).getAsJsonObject("data"), firstPage.getAsJsonObject("data"));
        assertEquals(pageList(jobGroup.getId(), jobId, -1, "", 1, 1).getAsJsonObject("data"), secondPage.getAsJsonObject("data"));
        long firstId = firstPage.getAsJsonObject("data").getAsJsonArray("data").get(0).getAsJsonObject().get("id").getAsLong();
        long secondId = secondPage.getAsJsonObject("data").getAsJsonArray("data").get(0).getAsJsonObject().get("id").getAsLong();
        assertTrue(firstId > secondId);

        JsonObject defaults = openApi(jobGroup.getId(), jobId, -1, "", null, null);
        assertEquals(200, defaults.get("code").getAsInt());
        assertEquals(pageList(jobGroup.getId(), jobId, -1, "", 0, 10).getAsJsonObject("data").get("total").getAsInt(),
                defaults.getAsJsonObject("data").get("total").getAsInt());
        assertFalse(defaults.getAsJsonObject("data").getAsJsonArray("data").isEmpty());
        JsonObject row = defaults.getAsJsonObject("data").getAsJsonArray("data").get(0).getAsJsonObject();
        assertTrue(row.has("id"));
        assertTrue(row.has("jobGroup"));
        assertTrue(row.has("jobId"));
        assertTrue(row.has("executorAddress"));
        assertTrue(row.has("executorHandler"));
        assertTrue(row.has("executorParam"));
        assertTrue(row.has("executorShardingParam"));
        assertTrue(row.has("executorFailRetryCount"));
        assertTrue(row.has("triggerTime"));
        assertTrue(row.has("triggerCode"));
        assertTrue(row.has("triggerMsg"));
        assertTrue(row.has("handleTime"));
        assertTrue(row.has("handleCode"));
        assertTrue(row.has("handleMsg"));
        assertTrue(row.has("alarmStatus"));

        JsonObject empty = openApi(jobGroup.getId(), nextJobId(), -1, filterTime, 0, 10);
        assertEquals(200, empty.get("code").getAsInt());
        assertEquals(0, empty.getAsJsonObject("data").get("total").getAsInt());
        assertEquals(0, empty.getAsJsonObject("data").getAsJsonArray("data").size());
    }

    private void assertSamePage(int jobGroupId, int jobId, int logStatus, String filterTime, int offset, int pagesize) throws Exception {
        assertEquals(pageList(jobGroupId, jobId, logStatus, filterTime, offset, pagesize).getAsJsonObject("data"),
                openApi(jobGroupId, jobId, logStatus, filterTime, offset, pagesize).getAsJsonObject("data"));
    }

    private JsonObject pageList(int jobGroupId, int jobId, int logStatus, String filterTime, int offset, int pagesize) throws Exception {
        MvcResult ret = mockMvc.perform(
                post("/joblog/pageList")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .cookie(cookie)
                        .param("offset", String.valueOf(offset))
                        .param("pagesize", String.valueOf(pagesize))
                        .param("jobGroup", String.valueOf(jobGroupId))
                        .param("jobId", String.valueOf(jobId))
                        .param("logStatus", String.valueOf(logStatus))
                        .param("filterTime", filterTime)
        ).andReturn();
        JsonObject body = JsonParser.parseString(ret.getResponse().getContentAsString()).getAsJsonObject();
        assertEquals(200, body.get("code").getAsInt());
        assertNotNull(body.getAsJsonObject("data").getAsJsonArray("data"));
        assertTrue(body.getAsJsonObject("data").has("total"));
        return body;
    }

    private JsonObject openApi(int jobGroupId, int jobId, int logStatus, String filterTime, Integer offset, Integer pagesize) throws Exception {
        StringBuilder json = new StringBuilder();
        json.append("{\"jobGroup\":").append(jobGroupId)
                .append(",\"jobId\":").append(jobId)
                .append(",\"logStatus\":").append(logStatus)
                .append(",\"filterTime\":\"").append(filterTime).append("\"");
        if (offset != null) {
            json.append(",\"offset\":").append(offset);
        }
        if (pagesize != null) {
            json.append(",\"pagesize\":").append(pagesize);
        }
        json.append("}");
        MvcResult ret = mockMvc.perform(
                post("/api/pageJobLog")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(Const.XXL_JOB_ACCESS_TOKEN, jobGroup.getAccessToken())
                        .header(Const.XXL_JOB_APPNAME, jobGroup.getAppname())
                        .content(json.toString())
        ).andReturn();
        JsonObject body = JsonParser.parseString(ret.getResponse().getContentAsString()).getAsJsonObject();
        assertEquals(200, body.get("code").getAsInt(), ret.getResponse().getContentAsString());
        return body;
    }

    private void saveLog(int groupId, int jobId, Date triggerTime, int triggerCode, int handleCode, String triggerMsg, String handleMsg) {
        XxlJobLog log = new XxlJobLog();
        log.setJobGroup(groupId);
        log.setJobId(jobId);
        log.setTriggerTime(triggerTime);
        log.setTriggerCode(triggerCode);
        log.setHandleCode(handleCode);
        xxlJobLogMapper.save(log);

        log.setExecutorAddress("127.0.0.1:9999");
        log.setExecutorHandler("demoJobHandler");
        log.setExecutorParam("param");
        log.setExecutorShardingParam("1/2");
        log.setExecutorFailRetryCount(0);
        log.setTriggerMsg(triggerMsg);
        xxlJobLogMapper.updateTriggerInfo(log);

        if (handleCode > 0) {
            log.setHandleTime(new Date(triggerTime.getTime() + 1000));
            log.setHandleMsg(handleMsg);
            xxlJobLogMapper.updateHandleInfo(log);
        }
    }

    private int nextJobId() {
        int jobId = 2_000_000_000 + jobIds.size();
        jobIds.add(jobId);
        return jobId;
    }

    private Date at(int year, int month, int day, int hour, int minute, int second) {
        Calendar calendar = Calendar.getInstance();
        calendar.set(year, month, day, hour, minute, second);
        calendar.set(Calendar.MILLISECOND, 0);
        return calendar.getTime();
    }

    private void assertFailLike(MvcResult result, String messagePart) throws Exception {
        JsonObject body = JsonParser.parseString(result.getResponse().getContentAsString()).getAsJsonObject();
        assertTrue(body.get("code").getAsInt() != 200, result.getResponse().getContentAsString());
        assertTrue(body.get("msg").getAsString().contains(messagePart), result.getResponse().getContentAsString());
    }

}
