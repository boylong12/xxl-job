package com.xxl.job.core.openapi.admin.dto;

import java.io.Serializable;

/**
 * 调度日志分页查询请求，字段与页面 /joblog/pageList 入参一致。
 *
 * @author zhanghl-e
 * @date 2026-12-30 16:22:59
 */
public class JobLogPageRequest implements Serializable {
    private static final long serialVersionUID = 42L;

    private Integer offset;
    private Integer pagesize;
    private int jobGroup;
    private int jobId;
    private int logStatus;
    private String filterTime;

    public JobLogPageRequest() {
    }

    public Integer getOffset() {
        return offset;
    }

    public void setOffset(Integer offset) {
        this.offset = offset;
    }

    public Integer getPagesize() {
        return pagesize;
    }

    public void setPagesize(Integer pagesize) {
        this.pagesize = pagesize;
    }

    public int getJobGroup() {
        return jobGroup;
    }

    public void setJobGroup(int jobGroup) {
        this.jobGroup = jobGroup;
    }

    public int getJobId() {
        return jobId;
    }

    public void setJobId(int jobId) {
        this.jobId = jobId;
    }

    public int getLogStatus() {
        return logStatus;
    }

    public void setLogStatus(int logStatus) {
        this.logStatus = logStatus;
    }

    public String getFilterTime() {
        return filterTime;
    }

    public void setFilterTime(String filterTime) {
        this.filterTime = filterTime;
    }

}
