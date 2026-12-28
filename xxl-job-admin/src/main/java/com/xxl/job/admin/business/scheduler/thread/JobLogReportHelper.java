package com.xxl.job.admin.business.scheduler.thread;

import com.xxl.job.admin.business.scheduler.config.XxlJobAdminBootstrap;
import com.xxl.tool.concurrent.CyclicThread;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Date;
import java.util.List;

/**
 * job log report helper
 *
 * @author xuxueli 2019-11-22
 */
public class JobLogReportHelper {
    private CyclicThread logReportThread;
    private LocalDate lastCleanDay;

    /**
     * start
     */
    public void start(){

        // log report thread
        logReportThread = new CyclicThread("JobLogReportHelper#logReportThread", true, new Runnable() {
            @Override
            public void run() {

                XxlJobAdminBootstrap admin = XxlJobAdminBootstrap.getInstance();
                ZoneId zone = ZoneId.systemDefault();
                LocalDate today = LocalDate.now(zone);
                // Local calendar days can be 23 or 25 hours long.
                for (int i = 0; i < 3; i++) {
                    LocalDate day = today.minusDays(i);
                    Date from = Date.from(day.atStartOfDay(zone).toInstant());
                    Date to = Date.from(day.plusDays(1).atStartOfDay(zone).toInstant());
                    var counts = admin.getXxlJobLogMapper().findLogReport(from, to);
                    admin.getXxlJobLogReportMapper().saveOrUpdate(counts.forDay(from));
                }

                // 2、log-clean: switch open & once each day
                if (admin.getLogretentiondays() > 0 && !today.equals(lastCleanDay)) {
                    Date clearBeforeTime = Date.from(today.minusDays(admin.getLogretentiondays()).atStartOfDay(zone).toInstant());

                    // clean expired log
                    List<Long> logIds = null;
                    do {
                        logIds = XxlJobAdminBootstrap.getInstance().getXxlJobLogMapper().findClearLogIds(0, 0, clearBeforeTime, 0, 1000);
                        if (logIds!=null && !logIds.isEmpty()) {
                            XxlJobAdminBootstrap.getInstance().getXxlJobLogMapper().clearLog(logIds);
                        }
                    } while (logIds!=null && !logIds.isEmpty());

                    // update clean time
                    lastCleanDay = today;
                }

            }
        }, 60 * 1000L, true);
        logReportThread.start();

    }

    /**
     * stop
     */
    public void stop(){
        logReportThread.stop();
    }

}
