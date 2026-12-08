package qingzhou.monitor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Dictionary;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.osgi.service.cm.Configuration;
import org.osgi.service.cm.ConfigurationAdmin;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.component.annotations.ReferenceCardinality;
import org.osgi.service.component.annotations.ReferencePolicy;
import qingzhou.logger.Logger;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;

/**
 * 后台定时采集 + 内存历史，只为监视中心页面提供数据（/history）。
 * 实时接口（/metrics）不经过这里，仍在请求时现场采集。
 */
// service 不能省：这个类没有实现接口，不显式声明就不会登记为服务，/history 的组件会因找不到依赖而无法启动
@Component(immediate = true, service = MetricsCollector.class)
public class MetricsCollector {
    // 配置可选：未配置的实例按默认值运行，升级后不需要补配置
    static final String CONFIG_PID = "qingzhou-monitor";
    static final int DEFAULT_INTERVAL_SECONDS = 30;
    static final int DEFAULT_RETENTION_HOURS = 6;
    // 序列数上限：达到后移除最久没有更新的序列，给新序列腾出位置，避免内存被撑爆
    static final int MAX_SERIES = 5000;
    // 单个来源的采集时限：应用或远程实例无响应时，不能让后台采集停住
    static final long PROVIDER_TIMEOUT_MILLIS = 10_000;

    private final Map<MetricProvider, String> providers = new ConcurrentHashMap<>();

    @Reference
    private Logger logger;
    @Reference
    private ConfigurationAdmin configAdmin;

    // 历史数据：采集线程写入，接口线程在锁内复制后使用
    private final Object historyLock = new Object();
    private final Map<String, Series> series = new LinkedHashMap<>();
    // 仍在采集中的来源：上一轮未返回的来源本轮跳过，不在工作线程里越积越多
    private final Set<String> running = ConcurrentHashMap.newKeySet();

    private volatile Snapshot snapshot;
    private ScheduledExecutorService scheduler;
    private ExecutorService workers;
    private long intervalMillis;
    private long retentionMillis;
    private int ringCapacity;

    @Reference(policy = ReferencePolicy.DYNAMIC, cardinality = ReferenceCardinality.MULTIPLE)
    protected void bindMetricProvider(MetricProvider provider, Map<String, Object> properties) {
        providers.put(provider, (String) properties.get(MetricProvider.PROVIDER_ID));
    }

    protected void unbindMetricProvider(MetricProvider provider) {
        providers.remove(provider);
    }

    @Activate
    public void start() {
        Dictionary<String, Object> config = readConfig();
        intervalMillis = TimeUnit.SECONDS.toMillis(bound(config, "interval", DEFAULT_INTERVAL_SECONDS, 5, 300));
        long retentionMillis = TimeUnit.HOURS.toMillis(
                bound(config, "retention_hours", DEFAULT_RETENTION_HOURS, 1, 72));
        this.retentionMillis = retentionMillis;
        ringCapacity = (int) (retentionMillis / intervalMillis) + 16;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> daemonThread(r, "qz-metrics-collector"));
        workers = Executors.newCachedThreadPool(r -> daemonThread(r, "qz-metrics-provider"));
        // 固定延迟：上一轮采集未结束时不会叠加下一轮
        scheduler.scheduleWithFixedDelay(this::collectSafely, 0, intervalMillis, TimeUnit.MILLISECONDS);
    }

    @Deactivate
    public void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        if (workers != null) {
            workers.shutdownNow();
            workers = null;
        }
        synchronized (historyLock) {
            series.clear();
        }
        snapshot = null;
    }

    /**
     * 监视中心页面一次取回的数据：最近一次采集的当前值与采集状态，以及时间范围内的历史。
     * 历史每个序列最多 maxPoints 个点（等间隔抽稀，最后一个点总是保留）。
     */
    public Map<String, Object> history(long from, long to, int maxPoints) {
        Snapshot last = snapshot;
        List<Map<String, Object>> current = new ArrayList<>();
        List<Map<String, Object>> history = new ArrayList<>();
        synchronized (historyLock) {
            for (Series item : series.values()) {
                if (last != null && item.lastAt == last.collectedAt) {
                    current.add(describe(item, "value", item.points.valueAt(item.points.size() - 1)));
                }
                int first = -1;
                int endIndex = -1;
                for (int i = 0; i < item.points.size(); i++) {
                    long time = item.points.timeAt(i);
                    if (time < from) continue;
                    if (time > to) break;
                    if (first < 0) first = i;
                    endIndex = i;
                }
                if (first < 0) continue;
                int count = endIndex - first + 1;
                int stride = Math.max(1, (int) Math.ceil((double) count / maxPoints));
                long[] times = new long[maxPoints + 1];
                double[] values = new double[maxPoints + 1];
                int size = 0;
                for (int i = first; i < endIndex; i += stride) {
                    times[size] = item.points.timeAt(i);
                    values[size] = item.points.valueAt(i);
                    size++;
                }
                times[size] = item.points.timeAt(endIndex);
                values[size] = item.points.valueAt(endIndex);
                size++;
                Map<String, Object> entry = describe(item, "times", copyOf(times, size));
                entry.put("values", copyOf(values, size));
                history.add(entry);
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("collectedAt", last == null ? 0L : last.collectedAt);
        body.put("durationMillis", last == null ? 0L : last.durationMillis);
        body.put("failedProviders", last == null ? Collections.emptyMap() : last.failedProviders);
        body.put("current", current);
        body.put("series", history);
        return body;
    }

    private void collectSafely() {
        try {
            collect();
        } catch (Throwable e) {
            logger.error("failed to collect metrics history", e);
        }
    }

    private void collect() {
        long startedAt = System.currentTimeMillis();
        Map<String, Set<Metric>> byProvider = new LinkedHashMap<>();
        Map<String, String> failed = new LinkedHashMap<>();
        for (Map.Entry<MetricProvider, String> entry : new ArrayList<>(providers.entrySet())) {
            MetricProvider provider = entry.getKey();
            String id = entry.getValue();
            String key = id + "@" + System.identityHashCode(provider);
            if (!running.add(key)) {
                failed.put(id, "busy");
                continue;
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
                return; // 组件已停止
            }
            try {
                byProvider.computeIfAbsent(id, k -> new LinkedHashSet<>()).addAll(
                        task.get(PROVIDER_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
            } catch (TimeoutException e) {
                // 不强行中断：等它自行返回；running 标记保证同一来源不会叠加采集
                failed.put(id, "timeout");
            } catch (ExecutionException e) {
                failed.put(id, String.valueOf(e.getCause()));
                logger.warn("failed to collect metrics of provider " + id + ": " + e.getCause());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        snapshot = new Snapshot(startedAt, System.currentTimeMillis() - startedAt, failed);
        appendHistory(startedAt, byProvider);
    }

    private void appendHistory(long collectedAt, Map<String, Set<Metric>> byProvider) {
        synchronized (historyLock) {
            for (Map.Entry<String, Set<Metric>> entry : byProvider.entrySet()) {
                for (Metric metric : entry.getValue()) {
                    String key;
                    try {
                        key = PrometheusFormat.seriesKey(entry.getKey(), metric);
                    } catch (IllegalArgumentException e) {
                        continue; // 非法标签名在文本输出时同样会被拒绝，这里不收录
                    }
                    Series item = series.get(key);
                    if (item == null) {
                        if (series.size() >= MAX_SERIES && !evictOldest(collectedAt)) {
                            // 现有序列都还在更新，确实超出了容量：放弃新序列，避免同一批序列轮流被挤出
                            continue;
                        }
                        item = new Series(key, PrometheusFormat.metricName(entry.getKey(), metric), metric,
                                PrometheusFormat.labelsOf(entry.getKey(), metric), ringCapacity);
                        series.put(key, item);
                    }
                    item.points.add(collectedAt, metric.getValue());
                    item.lastAt = collectedAt;
                }
            }
            // 已消失的序列（应用卸载、远程实例下线）超过保留时长后移除，长期运行不会越积越多
            long expireBefore = collectedAt - retentionMillis;
            series.values().removeIf(item -> item.lastAt < expireBefore);
        }
    }

    /**
     * 容量已满时腾出一个位置：移除最久没有更新的序列。
     * 返回 false 表示所有序列都还在更新，没有可以移除的。
     * 调用方须持有 historyLock。
     */
    private boolean evictOldest(long collectedAt) {
        Series oldest = null;
        for (Series item : series.values()) {
            if (oldest == null || item.lastAt < oldest.lastAt) oldest = item;
        }
        if (oldest == null || oldest.lastAt >= collectedAt) return false;
        series.remove(oldest.key);
        return true;
    }

    private Dictionary<String, Object> readConfig() {
        try {
            Configuration configuration = configAdmin.getConfiguration(CONFIG_PID, null);
            return configuration == null ? null : configuration.getProperties();
        } catch (Exception e) {
            logger.warn("failed to read configuration " + CONFIG_PID + ", defaults are used: " + e.getMessage());
            return null;
        }
    }

    private static int bound(Dictionary<String, Object> config, String key, int defaultValue, int min, int max) {
        Object raw = config == null ? null : config.get(key);
        int value = defaultValue;
        if (raw != null) {
            try {
                value = Integer.parseInt(String.valueOf(raw).trim());
            } catch (NumberFormatException e) {
                value = defaultValue;
            }
        }
        return value < min ? min : value > max ? max : value;
    }

    private static Thread daemonThread(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }

    private static Map<String, Object> describe(Series item, String field, Object value) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", item.name);
        entry.put("type", item.type.name().toLowerCase(Locale.ROOT));
        entry.put("help", item.description);
        entry.put("labels", item.labels);
        entry.put(field, value);
        return entry;
    }

    private static long[] copyOf(long[] source, int length) {
        long[] out = new long[length];
        System.arraycopy(source, 0, out, 0, length);
        return out;
    }

    private static double[] copyOf(double[] source, int length) {
        double[] out = new double[length];
        System.arraycopy(source, 0, out, 0, length);
        return out;
    }

    /** 最近一次采集的状态 */
    private static final class Snapshot {
        final long collectedAt;
        final long durationMillis;
        final Map<String, String> failedProviders;

        Snapshot(long collectedAt, long durationMillis, Map<String, String> failedProviders) {
            this.collectedAt = collectedAt;
            this.durationMillis = durationMillis;
            this.failedProviders = failedProviders;
        }
    }

    private static final class Series {
        final String key;
        final String name;
        final Metric.Type type;
        final String description;
        final Map<String, String> labels;
        final PointRing points;
        long lastAt;

        Series(String key, String name, Metric metric, Map<String, String> labels, int capacity) {
            this.key = key;
            this.name = name;
            this.type = metric.getType();
            this.description = metric.getDescription();
            this.labels = Collections.unmodifiableMap(labels);
            this.points = new PointRing(capacity);
        }
    }

    /** 定长环形数组：写满后覆盖最旧的点，不产生中间对象 */
    private static final class PointRing {
        private final long[] times;
        private final double[] values;
        private int size;
        private int head;

        PointRing(int capacity) {
            times = new long[capacity];
            values = new double[capacity];
        }

        void add(long time, double value) {
            if (size < times.length) {
                times[(head + size) % times.length] = time;
                values[(head + size) % times.length] = value;
                size++;
                return;
            }
            times[head] = time;
            values[head] = value;
            head = (head + 1) % times.length;
        }

        int size() {
            return size;
        }

        long timeAt(int index) {
            return times[(head + index) % times.length];
        }

        double valueAt(int index) {
            return values[(head + index) % times.length];
        }
    }
}
