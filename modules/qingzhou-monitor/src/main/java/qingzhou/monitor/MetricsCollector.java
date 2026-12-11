package qingzhou.monitor;

import java.util.*;
import java.util.concurrent.*;

import org.osgi.service.component.annotations.*;
import qingzhou.common.Configs;
import qingzhou.logger.Logger;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;

/**
 * 后台定时采集，结果交给 SeriesStore 留存历史，供监视中心页面（/history）读取。
 * 实时接口（/metrics）不经过这里，仍在请求时现场采集。
 */
// service 不能省：这个类没有实现接口，不显式声明就不会登记为服务，/history 的组件会因找不到依赖而无法启动
@Component(configurationPid = "qingzhou-monitor", configurationPolicy = ConfigurationPolicy.REQUIRE,
        service = MetricsCollector.class)
public class MetricsCollector {
    // 单个来源的采集时限：应用或远程实例无响应时，不能让一次采集停住；实时出口与历史采集同口径
    static final long PROVIDER_TIMEOUT_MILLIS = 10_000;

    private final Map<MetricProvider, String> providers = new ConcurrentHashMap<>();
    private final SeriesStore store = new SeriesStore();
    // 仍在采集中的来源：上一轮未返回的来源本轮跳过，不在工作线程里越积越多
    private final Set<String> running = ConcurrentHashMap.newKeySet();

    @Reference
    private Logger logger;

    // 最近一次采集的结果，采集线程写、接口线程读
    private volatile long collectedAt;
    private volatile long durationMillis;
    private volatile Map<String, String> failedProviders = Collections.emptyMap();

    private ScheduledExecutorService scheduler;
    private ExecutorService workers;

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
        store.reset(retentionMillis, intervalMillis);
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> daemonThread(r, "qz-metrics-collector"));
        workers = Executors.newCachedThreadPool(r -> daemonThread(r, "qz-metrics-provider"));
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
        store.clear();
        collectedAt = 0;
        durationMillis = 0;
        failedProviders = Collections.emptyMap();
    }

    /**
     * 监视中心页面一次取回的数据：最近一次采集的当前值与采集状态，以及时间范围内的历史。
     */
    public Map<String, Object> history(long from, long to, String lang) {
        long latest = collectedAt;
        SeriesStore.Report report = store.report(latest, from, to, lang);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("collectedAt", latest);
        body.put("durationMillis", durationMillis);
        body.put("failedProviders", failedProviders);
        body.put("providers", MetricTextRegistry.providerTitles(lang));
        body.put("current", report.current);
        body.put("series", report.history);
        return body;
    }

    private void collect() {
        long startedAt = System.currentTimeMillis();
        Map<String, Set<Metric>> byProvider = new LinkedHashMap<>();
        Map<String, String> failed = new LinkedHashMap<>();
        try {
            for (Map.Entry<MetricProvider, String> entry : new ArrayList<>(providers.entrySet())) {
                Set<Metric> collected = collectFrom(entry.getKey(), entry.getValue(), failed);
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
        durationMillis = System.currentTimeMillis() - startedAt;
        collectedAt = startedAt;
        failedProviders = failed;
        store.append(startedAt, byProvider);
    }

    /**
     * 单个来源在独立线程中采集并限时等待；失败或超时记入 failed 并返回 null。
     */
    private Set<Metric> collectFrom(MetricProvider provider, String id, Map<String, String> failed)
            throws InterruptedException {
        String key = id + "@" + System.identityHashCode(provider);
        if (!running.add(key)) {
            failed.put(id, "busy");
            return null;
        }
        Future<Set<Metric>> task;
        try {
            task = workers.submit(() -> {
                try {
                    return provider.collectMetrics();
                } finally {
                    running.remove(key);
                }
            });
        } catch (RejectedExecutionException e) {
            running.remove(key);
            throw e;
        }
        try {
            return task.get(PROVIDER_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            // 不强行中断：等它自行返回；running 标记保证同一来源不会叠加采集
            failed.put(id, "timeout");
        } catch (ExecutionException e) {
            failed.put(id, String.valueOf(e.getCause()));
            logger.warn("failed to collect metrics of provider " + id + ": " + e.getCause());
        }
        return null;
    }

    private static Thread daemonThread(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }
}
