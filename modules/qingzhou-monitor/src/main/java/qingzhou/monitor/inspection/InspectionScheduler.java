package qingzhou.monitor.inspection;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import qingzhou.logger.Logger;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 周期巡检调度：单线程每分钟检查「已开启且距上次巡检 ≥ 周期」，到点执行一次并记录历史。
 * <p>
 * 上次巡检时间取历史索引第一条的 at，不额外存键，重启后不会重复执行；周期改动后最多一分钟内生效。
 * 还没有任何留存数据时不写空记录；失败只记日志，下个周期再试。
 */
@Component(service = InspectionScheduler.class)
public class InspectionScheduler {
    @Reference
    private InspectionHistory history;
    @Reference
    private Logger logger;

    private ScheduledExecutorService scheduler;

    @Activate
    void activate() {
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "qz-inspection-scheduler");
            thread.setDaemon(true);
            return thread;
        });
        // 固定延迟：上一轮未结束时不会叠加下一轮
        scheduler.scheduleWithFixedDelay(this::check, 60, 60, TimeUnit.SECONDS);
    }

    @Deactivate
    void deactivate() {
        if (scheduler != null) scheduler.shutdownNow();
        scheduler = null;
    }

    private void check() {
        try {
            InspectionHistory.Settings settings = history.settings();
            if (!settings.enabled) return;
            long period = TimeUnit.HOURS.toMillis(settings.intervalHours);
            long last = history.lastRecordAt();
            if (last > 0 && System.currentTimeMillis() - last < period) return;
            history.record("scheduled", null);
        } catch (Throwable e) {
            // 调度任务一旦抛出会被永久取消，必须兜住
            logger.warn("定时巡检失败: " + e);
        }
    }
}
