package qingzhou.monitor.history;

import org.osgi.service.component.annotations.*;
import qingzhou.common.Configs;
import qingzhou.logger.Logger;
import qingzhou.monitor.MetricTextRegistry;
import qingzhou.monitor.MonitorHandler;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;

import java.util.*;
import java.util.concurrent.*;

/**
 * 后台定时采集，结果交给 HistorySeriesStore 留存历史，供监视中心页面（/history）读取。
 * 实时接口（/metrics）不经过这里，仍在请求时现场采集。
 */
// service 不能省：这个类没有实现接口，不显式声明就不会登记为服务，/history 的组件会因找不到依赖而无法启动
@Component(configurationPid = "qingzhou-monitor", configurationPolicy = ConfigurationPolicy.REQUIRE,
        service = HistoryMetricsCollector.class)
public class HistoryMetricsCollector {
    @Reference
    private Logger logger;

    private final Map<MetricProvider, String> providers = new ConcurrentHashMap<>();
    private final HistorySeriesStore store = new HistorySeriesStore();

    // 上一轮未返回的来源本轮跳过，不在工作线程里越积越多。仍在采集中的来源：按实例身份标记（identity，不受 equals/hashCode 覆写影响），
    private final Set<MetricProvider> running =
            Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));

    // 最近一次采集的状态快照：与 store 留存同锁发布/读取（见 collect/history/stop），读侧不会看到跨轮混搭
    private Snapshot snapshot = Snapshot.EMPTY;

    private ScheduledExecutorService scheduler;
    private ExecutorService workers;

    // 留存口径（start() 里定界后的值）：巡检接口回显给页面，说明统计覆盖的时间范围
    private long intervalMillis;
    private long retentionMillis;

    @Reference(policy = ReferencePolicy.DYNAMIC, cardinality = ReferenceCardinality.MULTIPLE)
    protected void bindMetricProvider(MetricProvider provider, Map<String, Object> properties) {
        providers.put(provider, (String) properties.get(MetricProvider.PROVIDER_ID));
    }

    protected void unbindMetricProvider(MetricProvider provider) {
        providers.remove(provider);
    }

    @Activate
    public void start(Map<String, String> config) {
        Configs configs = new Configs(config);

        long intervalMillis = TimeUnit.SECONDS.toMillis(configs.between("collect_interval_seconds", 5, 300, 30));
        long retentionMillis = TimeUnit.HOURS.toMillis(configs.between("retention_hours", 1, 72, 6));
        this.intervalMillis = intervalMillis;
        this.retentionMillis = retentionMillis;
        store.reset(retentionMillis, intervalMillis);

        workers = Executors.newCachedThreadPool(r -> daemonThread(r, "qz-metrics-provider"));
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> daemonThread(r, "qz-metrics-collector"));
        // 固定延迟：上一轮采集未结束时不会叠加下一轮
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                collect();
            } catch (Throwable e) {
                logger.error("failed to collect metrics history", e);
            }
        }, 0, intervalMillis, TimeUnit.MILLISECONDS);
    }

    @Deactivate
    public void stop() {
        if (scheduler != null) scheduler.shutdownNow();
        if (workers != null) workers.shutdownNow();
        scheduler = null;
        workers = null;
        synchronized (store) {
            store.clear();
            snapshot = Snapshot.EMPTY;
        }
    }

    /**
     * 监视中心页面一次取回的数据：最近一次采集的当前值与采集状态，以及时间范围内的历史。
     * withHistory 为 false 时不取历史，series 为空：页面先用当前值渲染，再补取历史。
     */
    Map<String, Object> history(long from, long to, String lang, boolean withHistory) {
        Snapshot latest;
        HistorySeriesStore.Report report;
        // 与采集侧的同锁发布配对：状态与留存要么整轮旧、要么整轮新
        synchronized (store) {
            latest = snapshot;
            report = store.report(from, to, lang, withHistory);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("collectedAt", latest.collectedAt);
        body.put("durationMillis", latest.durationMillis);
        body.put("failedProviders", latest.failedProviders);
        body.put("providers", MetricTextRegistry.providerTitles(lang));
        body.put("current", report.current);
        body.put("series", report.history);
        return body;
    }

    /**
     * 系统巡检页面的数据：最近一次采集状态，以及各序列在时间范围内的统计（见 HistorySeriesStore.summarize）。
     * 统计在请求时一次算完，不新增采集与存储；判定与展示由页面负责。
     */
    Map<String, Object> inspection(long from, long to, String lang) {
        return inspection(from, to, lang, true);
    }

    /**
     * 系统巡检页面的数据：最近一次采集状态，以及各序列在时间范围内的统计与分桶（见 HistorySeriesStore.summarize）。
     * 统计在请求时一次算完，不新增采集与存储；判定由 InspectionEvaluator 完成。
     * withText 为 false 时不带标题与说明，供巡检历史落盘（读取时按语言重新解析）。
     */
    Map<String, Object> inspection(long from, long to, String lang, boolean withText) {
        // 窗口不超过留存时长：更早的采样已被留存策略丢弃，窗口按留存截断
        long windowFrom = Math.max(from, to - retentionMillis);
        Snapshot latest;
        List<Map<String, Object>> items;
        // 与 history 同一把锁：状态与留存要么整轮旧、要么整轮新
        synchronized (store) {
            latest = snapshot;
            items = store.summarize(windowFrom, to, lang, withText, intervalMillis);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("collectedAt", latest.collectedAt);
        body.put("durationMillis", latest.durationMillis);
        body.put("failedProviders", latest.failedProviders);
        body.put("providers", MetricTextRegistry.providerTitles(lang));
        body.put("intervalMillis", intervalMillis);
        body.put("retentionMillis", retentionMillis);
        body.put("from", windowFrom);
        body.put("to", to);
        body.put("items", items);
        return body;
    }

    long intervalMillis() {
        return intervalMillis;
    }

    long retentionMillis() {
        return retentionMillis;
    }

    private void collect() {
        long startedAt = System.currentTimeMillis();
        Map<String, Set<Metric>> byProvider = new LinkedHashMap<>();
        Map<String, String> failed = new LinkedHashMap<>();
        try {
            for (Map.Entry<MetricProvider, String> entry : new ArrayList<>(providers.entrySet())) {
                Set<Metric> collected = collectMetricsWithTimeout(entry.getKey(), entry.getValue(), failed);
                if (collected != null) {
                    byProvider.computeIfAbsent(entry.getValue(), k -> new LinkedHashSet<>()).addAll(collected);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return; // 采集线程被停用
        } catch (RejectedExecutionException e) {
            return; // 工作线程池已关闭：组件正在停用
        }
        long duration = System.currentTimeMillis() - startedAt;
        // 留存与状态快照同锁发布：消除"collectedAt 已更新、append 未完成"导致 current 短暂为空的窗口
        synchronized (store) {
            store.append(startedAt, byProvider);
            snapshot = new Snapshot(startedAt, duration, Collections.unmodifiableMap(failed));
        }
    }

    /**
     * 单个来源在独立线程中采集并限时等待；失败或超时记入 failed 并返回 null。
     */
    private Set<Metric> collectMetricsWithTimeout(MetricProvider provider, String id, Map<String, String> failed)
            throws InterruptedException {
        if (!running.add(provider)) {
            failed.put(id, "busy");
            return null;
        }

        Future<Set<Metric>> task;
        try {
            task = workers.submit(() -> {
                try {
                    return provider.collectMetrics();
                } finally {
                    running.remove(provider);
                }
            });
        } catch (RejectedExecutionException e) {
            running.remove(provider);
            throw e;
        }

        try {
            return task.get(MonitorHandler.PROVIDER_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            // 不强行中断：等它自行返回；running 标记保证同一来源不会叠加采集
            failed.put(id, "timeout");
        } catch (ExecutionException e) {
            // 异常文本可能带路径、连接串等内部信息，只回固定类别；详情只进服务端日志
            failed.put(id, "error");
            logger.warn("failed to collect metrics of provider " + id + ": " + e.getCause());
        }

        return null;
    }

    private static Thread daemonThread(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }

    // 不可变状态快照：整体替换，避免多字段先后写被读侧看到混搭
    private static final class Snapshot {
        static final Snapshot EMPTY = new Snapshot(0, 0, Collections.emptyMap());

        final long collectedAt;
        final long durationMillis;
        final Map<String, String> failedProviders;

        Snapshot(long collectedAt, long durationMillis, Map<String, String> failedProviders) {
            this.collectedAt = collectedAt;
            this.durationMillis = durationMillis;
            this.failedProviders = failedProviders;
        }
    }
}
