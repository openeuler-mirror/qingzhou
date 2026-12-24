package qingzhou.monitor.history;

import java.util.*;
import java.util.concurrent.*;

import org.osgi.service.component.annotations.*;
import qingzhou.common.Configs;
import qingzhou.logger.Logger;
import qingzhou.monitor.MetricTextRegistry;
import qingzhou.monitor.MonitorHandler;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;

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

    // 最近一次采集的状态快照：与 store 留存同锁发布/读取（见 collect/history/read/stop），读侧不会看到跨轮混搭
    private StateSnapshot stateSnapshot = StateSnapshot.EMPTY;

    private ScheduledExecutorService scheduler;
    private ExecutorService workers;

    // 留存口径（start() 里定界后的值）：巡检等消费方回显给页面，说明统计覆盖的时间范围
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

        this.intervalMillis = TimeUnit.SECONDS.toMillis(configs.between("collect_interval_seconds", 5, 300, 30));
        this.retentionMillis = TimeUnit.HOURS.toMillis(configs.between("retention_hours", 1, 72, 6));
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
            stateSnapshot = StateSnapshot.EMPTY;
        }
    }

    /**
     * 监视中心页面一次取回的数据：最近一次采集的当前值与采集状态，以及时间范围内的历史。
     * withHistory 为 false 时不取历史，series 为空：页面先用当前值渲染，再补取历史。
     */
    Map<String, Object> history(long from, long to, String lang, boolean withHistory) {
        StateSnapshot latest;
        HistorySeriesStore.Report report;
        // 与采集侧的同锁发布配对：状态与留存要么整轮旧、要么整轮新
        synchronized (store) {
            latest = stateSnapshot;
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
     * 与采集发布同锁读取状态快照与留存数据：要么整轮旧、要么整轮新（与 history 同一约束）。
     * reader 在留存锁内执行，只做内存读取与统计，不做耗时 IO；统计口径由消费方自定，本层不感知。
     */
    public <R> R read(StateReader<R> reader) {
        synchronized (store) {
            return reader.read(stateSnapshot, store);
        }
    }

    /**
     * 一致性读回调：快照与留存同锁配对，见 {@link #read}
     */
    @FunctionalInterface
    public interface StateReader<R> {
        R read(StateSnapshot stateSnapshot, HistorySeriesStore store);
    }

    public long intervalMillis() {
        return intervalMillis;
    }

    public long retentionMillis() {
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
            stateSnapshot = new StateSnapshot(startedAt, duration, Collections.unmodifiableMap(failed));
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
    public static final class StateSnapshot {
        private static final StateSnapshot EMPTY = new StateSnapshot(0, 0, Collections.emptyMap());

        public final long collectedAt;
        public final long durationMillis;
        public final Map<String, String> failedProviders;

        StateSnapshot(long collectedAt, long durationMillis, Map<String, String> failedProviders) {
            this.collectedAt = collectedAt;
            this.durationMillis = durationMillis;
            this.failedProviders = failedProviders;
        }
    }
}
