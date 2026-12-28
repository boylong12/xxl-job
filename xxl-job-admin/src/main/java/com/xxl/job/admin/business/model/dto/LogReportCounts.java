package com.xxl.job.admin.business.model.dto;

import com.xxl.job.admin.business.model.XxlJobLogReport;
import java.util.Date;

/**
 * Counts returned by the daily aggregate before conversion to the report table's INT columns.
 *
 * @author zhanghl-e
 * @date 2026-12-28 14:50:11
 */
public record LogReportCounts(long total, long running, long success) {
    public XxlJobLogReport forDay(Date day) {
        XxlJobLogReport report = new XxlJobLogReport();
        report.setTriggerDay(day);
        report.setRunningCount(Math.toIntExact(running));
        report.setSucCount(Math.toIntExact(success));
        report.setFailCount(Math.toIntExact(total - running - success));
        report.setUpdateTime(new Date());
        return report;
    }
}
