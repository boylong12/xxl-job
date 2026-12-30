package com.xxl.job.admin.business.scheduler.openapi.impl;

import com.xxl.job.admin.business.mapper.XxlJobLogMapper;
import com.xxl.job.admin.business.model.XxlJobInfo;
import com.xxl.job.admin.business.model.XxlJobLog;
import com.xxl.job.admin.business.service.XxlJobService;
import com.xxl.job.admin.framework.constant.Consts;
import com.xxl.job.core.openapi.admin.AdminJobBiz;
import com.xxl.job.core.openapi.admin.dto.JobAddRequest;
import com.xxl.job.core.openapi.admin.dto.JobLogDTO;
import com.xxl.job.core.openapi.admin.dto.JobLogPageRequest;
import com.xxl.job.core.openapi.admin.dto.JobOperateRequest;
import com.xxl.job.core.openapi.admin.dto.JobTriggerRequest;
import com.xxl.job.core.openapi.admin.dto.JobUpdateRequest;
import com.xxl.sso.core.model.LoginInfo;
import com.xxl.tool.concurrent.TokenBucket;
import com.xxl.tool.core.DateTool;
import com.xxl.tool.core.StringTool;
import com.xxl.tool.response.PageModel;
import com.xxl.tool.response.Response;
import com.xxl.tool.response.ResponseCode;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Date;
import java.util.List;

/**
 * openapi admin job service, delegates to XxlJobService with a system-level LoginInfo
 */
@Service
public class AdminJobBizImpl implements AdminJobBiz {

    @Resource
    private XxlJobService xxlJobService;

    @Resource
    private XxlJobLogMapper xxlJobLogMapper;

    /**
     * openapi login info
     */
    private final LoginInfo OPENAPI_LOGIN_INFO = new LoginInfo(
            "0",
            "openapi",
            "OpenAPI",
            null,
            List.of(Consts.ADMIN_ROLE),
            null,
            -1L,
            null);

    /**
     * token bucket, for rate limiting
     */
    private final TokenBucket tokenBucket = TokenBucket.create(100, Duration.ofSeconds(30));

    @Override
    public Response<String> addJob(JobAddRequest request) {

        // rate limit
        if (!tokenBucket.tryAcquire(1, Duration.ofMillis(1000L))) {
            return Response.of(ResponseCode.CODE_502.getCode(), "Too many requests, please try again later.");
        }

        // convert JobAddRequest to XxlJobInfo
        XxlJobInfo jobInfo = new XxlJobInfo();
        jobInfo.setJobGroup(request.getJobGroup());
        jobInfo.setName(request.getName());
        jobInfo.setAuthor(request.getAuthor());
        jobInfo.setAlarmEmail(request.getAlarmEmail());
        jobInfo.setScheduleType(request.getScheduleType());
        jobInfo.setScheduleConf(request.getScheduleConf());
        jobInfo.setMisfireStrategy(request.getMisfireStrategy());
        jobInfo.setExecutorRouteStrategy(request.getExecutorRouteStrategy());
        jobInfo.setExecutorHandler(request.getExecutorHandler());
        jobInfo.setExecutorParam(request.getExecutorParam());
        jobInfo.setExecutorBlockStrategy(request.getExecutorBlockStrategy());
        jobInfo.setExecutorTimeout(request.getExecutorTimeout());
        jobInfo.setExecutorFailRetryCount(request.getExecutorFailRetryCount());
        jobInfo.setGlueType(request.getGlueType());
        jobInfo.setGlueSource(request.getGlueSource());
        jobInfo.setGlueRemark(request.getGlueRemark());
        jobInfo.setChildJobId(null);

        // add job
        return xxlJobService.add(jobInfo, OPENAPI_LOGIN_INFO);
    }

    @Override
    public Response<String> updateJob(JobUpdateRequest request) {

        // rate limit
        if (!tokenBucket.tryAcquire(1, Duration.ofMillis(1000L))) {
            return Response.of(ResponseCode.CODE_502.getCode(), "Too many requests, please try again later.");
        }

        // convert JobUpdateRequest to XxlJobInfo
        XxlJobInfo jobInfo = new XxlJobInfo();
        jobInfo.setId(request.getId());
        jobInfo.setJobGroup(0);
        jobInfo.setName(request.getName());
        jobInfo.setAuthor(request.getAuthor());
        jobInfo.setAlarmEmail(request.getAlarmEmail());
        jobInfo.setScheduleType(request.getScheduleType());
        jobInfo.setScheduleConf(request.getScheduleConf());
        jobInfo.setMisfireStrategy(request.getMisfireStrategy());
        jobInfo.setExecutorRouteStrategy(request.getExecutorRouteStrategy());
        jobInfo.setExecutorHandler(request.getExecutorHandler());
        jobInfo.setExecutorParam(request.getExecutorParam());
        jobInfo.setExecutorBlockStrategy(request.getExecutorBlockStrategy());
        jobInfo.setExecutorTimeout(request.getExecutorTimeout());
        jobInfo.setExecutorFailRetryCount(request.getExecutorFailRetryCount());
        jobInfo.setGlueType(request.getGlueType());
        jobInfo.setGlueSource(request.getGlueSource());
        jobInfo.setGlueRemark(request.getGlueRemark());
        jobInfo.setChildJobId(null);

        // update job
        return xxlJobService.update(jobInfo, OPENAPI_LOGIN_INFO);
    }

    @Override
    public Response<String> removeJob(JobOperateRequest request) {

        // rate limit
        if (!tokenBucket.tryAcquire(1, Duration.ofMillis(1000L))) {
            return Response.of(ResponseCode.CODE_502.getCode(), "Too many requests, please try again later.");
        }

        return xxlJobService.remove(request.getId(), OPENAPI_LOGIN_INFO);
    }

    @Override
    public Response<String> startJob(JobOperateRequest request) {

        // rate limit
        if (!tokenBucket.tryAcquire(1, Duration.ofMillis(1000L))) {
            return Response.of(ResponseCode.CODE_502.getCode(), "Too many requests, please try again later.");
        }

        return xxlJobService.start(request.getId(), OPENAPI_LOGIN_INFO);
    }

    @Override
    public Response<String> stopJob(JobOperateRequest request) {

        // rate limit
        if (!tokenBucket.tryAcquire(1, Duration.ofMillis(1000L))) {
            return Response.of(ResponseCode.CODE_502.getCode(), "Too many requests, please try again later.");
        }

        return xxlJobService.stop(request.getId(), OPENAPI_LOGIN_INFO);
    }

    @Override
    public Response<String> triggerJob(JobTriggerRequest request) {

        // rate limit
        if (!tokenBucket.tryAcquire(1, Duration.ofMillis(1000L))) {
            return Response.of(ResponseCode.CODE_502.getCode(), "Too many requests, please try again later.");
        }

        return xxlJobService.trigger(
                OPENAPI_LOGIN_INFO,
                request.getId(),
                request.getExecutorParam(),
                request.getAddressList());
    }

    @Override
    public Response<PageModel<JobLogDTO>> pageJobLog(JobLogPageRequest request) {

        // rate limit
        if (!tokenBucket.tryAcquire(1, Duration.ofMillis(1000L))) {
            return Response.of(ResponseCode.CODE_502.getCode(), "Too many requests, please try again later.");
        }
        if (request == null) {
            return Response.ofFail("invalid request, requestBody empty.");
        }

        int offset = request.getOffset() == null ? 0 : request.getOffset();
        int pagesize = request.getPagesize() == null ? 10 : request.getPagesize();

        Date triggerTimeStart = null;
        Date triggerTimeEnd = null;
        if (StringTool.isNotBlank(request.getFilterTime())) {
            String[] temp = request.getFilterTime().split(" - ");
            if (temp.length == 2) {
                triggerTimeStart = DateTool.parseDateTime(temp[0]);
                triggerTimeEnd = DateTool.parseDateTime(temp[1]);
            }
        }

        List<XxlJobLog> list = xxlJobLogMapper.pageList(offset, pagesize, request.getJobGroup(), request.getJobId(), triggerTimeStart, triggerTimeEnd, request.getLogStatus());
        int listCount = xxlJobLogMapper.pageListCount(offset, pagesize, request.getJobGroup(), request.getJobId(), triggerTimeStart, triggerTimeEnd, request.getLogStatus());

        List<JobLogDTO> listDTO = list.stream().map(this::toJobLogDTO).toList();

        PageModel<JobLogDTO> pageModel = new PageModel<>();
        pageModel.setData(listDTO);
        pageModel.setTotal(listCount);
        return Response.ofSuccess(pageModel);
    }

    private JobLogDTO toJobLogDTO(XxlJobLog xxlJobLog) {
        JobLogDTO dto = new JobLogDTO();
        dto.setId(xxlJobLog.getId());
        dto.setJobGroup(xxlJobLog.getJobGroup());
        dto.setJobId(xxlJobLog.getJobId());
        dto.setExecutorAddress(xxlJobLog.getExecutorAddress());
        dto.setExecutorHandler(xxlJobLog.getExecutorHandler());
        dto.setExecutorParam(xxlJobLog.getExecutorParam());
        dto.setExecutorShardingParam(xxlJobLog.getExecutorShardingParam());
        dto.setExecutorFailRetryCount(xxlJobLog.getExecutorFailRetryCount());
        dto.setTriggerTime(xxlJobLog.getTriggerTime() != null ? DateTool.formatDateTime(xxlJobLog.getTriggerTime()) : null);
        dto.setTriggerCode(xxlJobLog.getTriggerCode());
        dto.setTriggerMsg(xxlJobLog.getTriggerMsg());
        dto.setHandleTime(xxlJobLog.getHandleTime() != null ? DateTool.formatDateTime(xxlJobLog.getHandleTime()) : null);
        dto.setHandleCode(xxlJobLog.getHandleCode());
        dto.setHandleMsg(xxlJobLog.getHandleMsg());
        dto.setAlarmStatus(xxlJobLog.getAlarmStatus());
        return dto;
    }

}
