package qingzhou.monitor.inspection;

import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.IntToDoubleFunction;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.logger.Logger;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;
import qingzhou.monitor.history.HistoryMetricsCollector;
import qingzhou.monitor.history.HistorySeriesStore;

/**
 * 巡检统计（自留存层迁出）：窗口统计、分桶、计数重置与环形回绕，
 * 以及留存窗口截断与采集口径回显（interval/retention 单一来源于采集器）。
 * 不起 OSGi 容器：反射注入 collector，经留存层 append 驱动数据；reset/append 为留存层包级方法，跨包经反射调用。
 */
public class InspectionHistoryTest {
    private static final String PROVIDER = "test";
    private static final String METRIC = "gauge_a";
    private static final long INTERVAL = 1000L;
    private static final long BASE = 1_700_000_000_000L;
    private static final long RETENTION = TimeUnit.HOURS.toMillis(1);

    private static final Method RESET;
    private static final Method APPEND;

    static {
        try {
            RESET = HistorySeriesStore.class.getDeclaredMethod("reset", long.class, long.class);
            RESET.setAccessible(true);
            APPEND = HistorySeriesStore.class.getDeclaredMethod("append", long.class, Map.class);
            APPEND.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @Test
    public void summarize_window_returnsStats() throws Exception {
        InspectionHistory history = newHistory();
        appendSeries(history, 10); // 值依次为 0..9
        Map<String, Object> item = onlyItem(history, BASE, BASE + 9 * INTERVAL);
        Assert.assertEquals(item.get("count"), 10);
        Assert.assertEquals(item.get("first"), 0d);
        Assert.assertEquals(item.get("last"), 9d);
        Assert.assertEquals(item.get("min"), 0d);
        Assert.assertEquals(item.get("max"), 9d);
        Assert.assertEquals(item.get("avg"), 4.5d);
        Assert.assertEquals(item.get("firstAt"), BASE);
        Assert.assertEquals(item.get("lastAt"), BASE + 9 * INTERVAL);
        Assert.assertFalse(item.containsKey("recent"), "状态型序列不给 recent");
    }

    @Test
    public void summarize_partialWindow_usesPointsInsideOnly() throws Exception {
        InspectionHistory history = newHistory();
        appendSeries(history, 10);
        Map<String, Object> item = onlyItem(history, BASE + 3 * INTERVAL, BASE + 6 * INTERVAL);
        Assert.assertEquals(item.get("count"), 4);
        Assert.assertEquals(item.get("first"), 3d);
        Assert.assertEquals(item.get("last"), 6d);
        Assert.assertEquals(item.get("min"), 3d);
        Assert.assertEquals(item.get("max"), 6d);
        Assert.assertEquals(item.get("avg"), 4.5d);
        Assert.assertEquals(item.get("firstAt"), BASE + 3 * INTERVAL);
        Assert.assertEquals(item.get("lastAt"), BASE + 6 * INTERVAL);
    }

    @Test
    public void summarize_windowWithoutPoints_returnsNoItems() throws Exception {
        InspectionHistory history = newHistory();
        appendSeries(history, 5);
        Assert.assertTrue(items(history, BASE + 10 * INTERVAL, BASE + 20 * INTERVAL).isEmpty());
        Assert.assertTrue(items(history, BASE - 20 * INTERVAL, BASE - 10 * INTERVAL).isEmpty());
    }

    @Test
    public void summarize_wrappedBuffer_readsInLogicalOrder() throws Exception {
        InspectionHistory history = newHistory();
        // 窗口截断口径放宽到 2h（缓冲容量仍 1h），让全缓冲窗口不被留存截断，单测环形回绕本身
        setField(getField(history, "collector"), "retentionMillis", TimeUnit.HOURS.toMillis(2));
        // 容量 3616：写 3626 个点后最旧的 10 个被覆盖，窗口跨过数组末尾，统计必须按逻辑顺序读
        appendSeries(history, 3626);
        Map<String, Object> item = onlyItem(history, BASE + 10 * INTERVAL, BASE + 3625 * INTERVAL);
        Assert.assertEquals(item.get("count"), 3616);
        Assert.assertEquals(item.get("first"), 10d);
        Assert.assertEquals(item.get("last"), 3625d);
        Assert.assertEquals(item.get("min"), 10d);
        Assert.assertEquals(item.get("max"), 3625d);
        Assert.assertEquals(item.get("firstAt"), BASE + 10 * INTERVAL);
        Assert.assertEquals(item.get("lastAt"), BASE + 3625 * INTERVAL);
    }

    @Test
    public void summarize_counter_recentIsGrowthOfLastFiveMinutes() throws Exception {
        InspectionHistory history = newHistory();
        // 累计值每秒 +1：最近 5 分钟（300 个点）的增量应为 300
        appendCounter(history, 400, i -> i);
        Map<String, Object> item = onlyItem(history, BASE, BASE + 399 * INTERVAL);
        Assert.assertEquals(item.get("recent"), 300d);
        // 窗口不足 5 分钟：基准取窗口首值
        Assert.assertEquals(onlyItem(history, BASE + 350 * INTERVAL, BASE + 399 * INTERVAL).get("recent"), 49d);
    }

    @Test
    public void summarize_counterReset_recentIsNegative() throws Exception {
        InspectionHistory history = newHistory();
        // 计数被重置（值变小）：recent 为负，由调用方按"已重置"处理
        appendCounter(history, 20, i -> i < 10 ? 100 : 5);
        Map<String, Object> item = onlyItem(history, BASE, BASE + 19 * INTERVAL);
        Assert.assertEquals(item.get("last"), 5d);
        Assert.assertEquals(item.get("recent"), -95d);
    }

    @Test
    public void summarize_buckets_gaugeAveragesPerBucket() throws Exception {
        InspectionHistory history = newHistory();
        appendSeries(history, 12); // 值 0..11，每秒一个点；窗口 12 秒正好 12 个桶
        Map<String, Object> item = InspectionHistory.itemsOf(
                history.inspection(BASE, BASE + 12 * INTERVAL, "zh", false).get("items")).get(0);
        Double[] window = (Double[]) item.get("window");
        Assert.assertEquals(window.length, InspectionHistory.BUCKETS);
        for (int i = 0; i < window.length; i++) {
            Assert.assertEquals(window[i].doubleValue(), (double) i, "桶 " + i);
        }
        // 窗口不足一小时：趋势桶与窗口桶同范围
        Assert.assertEquals(((Double[]) item.get("trend"))[11].doubleValue(), 11d);
        Assert.assertEquals(item.get("providerId"), PROVIDER);
        Assert.assertEquals(item.get("metricName"), METRIC);
        Assert.assertFalse(item.containsKey("title"), "withText=false 时不带标题");
    }

    @Test
    public void summarize_withText_includesTitleAndHelp() throws Exception {
        InspectionHistory history = newHistory();
        appendSeries(history, 3);
        // 回归：withText=true 必须透传到条目构建，实时巡检页面依赖标题与说明
        Map<String, Object> item = onlyItem(history, BASE, BASE + 2 * INTERVAL);
        Assert.assertTrue(item.containsKey("title"), "withText=true 时必须带标题");
        Assert.assertTrue(item.containsKey("help"), "withText=true 时必须带说明");
    }

    @Test
    public void summarize_buckets_missingSamples_areNull() throws Exception {
        InspectionHistory history = newHistory();
        appendSeries(history, 6); // 只写前 6 个点，后 6 个桶没有采样
        Double[] window = (Double[]) InspectionHistory.itemsOf(
                history.inspection(BASE, BASE + 12 * INTERVAL, "zh", false).get("items")).get(0).get("window");
        Assert.assertEquals(window[5].doubleValue(), 5d);
        Assert.assertNull(window[6]);
        Assert.assertNull(window[11]);
    }

    @Test
    public void summarize_buckets_counterUsesIncrement() throws Exception {
        InspectionHistory history = newHistory();
        appendCounter(history, 12, i -> i); // 每秒 +1
        Map<String, Object> item = InspectionHistory.itemsOf(
                history.inspection(BASE, BASE + 12 * INTERVAL, "zh", false).get("items")).get(0);
        Double[] window = (Double[]) item.get("window");
        Assert.assertEquals(window[0].doubleValue(), 0d, "窗口首点没有基准，不产生增量");
        for (int i = 1; i < window.length; i++) {
            Assert.assertEquals(window[i].doubleValue(), 1d, "桶 " + i);
        }
        Assert.assertEquals(item.get("resets"), 0);
    }

    @Test
    public void summarize_buckets_counterReset_countsReset() throws Exception {
        InspectionHistory history = newHistory();
        appendCounter(history, 12, i -> i < 6 ? 100 : 5); // 第 7 个点计数被重置，之后不再变化
        Map<String, Object> item = InspectionHistory.itemsOf(
                history.inspection(BASE, BASE + 12 * INTERVAL, "zh", false).get("items")).get(0);
        Assert.assertEquals(item.get("resets"), 1);
        Double[] window = (Double[]) item.get("window");
        for (int i = 0; i < window.length; i++) {
            Assert.assertEquals(window[i].doubleValue(), 0d, "重置与持平都不产生增量，桶 " + i);
        }
    }

    @Test
    public void trendBucketMillis_keepsTwoSamplesPerBucket() {
        Assert.assertEquals(InspectionHistory.trendBucketMillis(1000), 5 * 60 * 1000L);
        Assert.assertEquals(InspectionHistory.trendBucketMillis(4 * 60 * 1000L), 8 * 60 * 1000L);
    }

    @Test
    public void inspection_windowTruncatedByCollectorRetention() throws Exception {
        InspectionHistory history = newHistory();
        appendSeries(history, 10);
        // 回归：窗口截断与口径回显必须取采集器的实际配置（单一来源），不得另读一份配置
        long to = BASE + 9 * INTERVAL;
        Map<String, Object> body = history.inspection(0, to, "zh");
        Assert.assertEquals(body.get("from"), to - RETENTION);
        Assert.assertEquals(body.get("intervalMillis"), INTERVAL);
        Assert.assertEquals(body.get("retentionMillis"), RETENTION);
    }

    @Test
    public void inspection_afterCollect_returnsStatsWithRetentionScope() throws Exception {
        HistoryMetricsCollector collector = new HistoryMetricsCollector();
        ExecutorService workers = Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "test-inspection-provider");
            thread.setDaemon(true);
            return thread;
        });
        try {
            setField(collector, "logger", loggerStub());
            setField(collector, "workers", workers);
            setField(collector, "intervalMillis", 30_000L);
            setField(collector, "retentionMillis", TimeUnit.HOURS.toMillis(6));
            RESET.invoke(storeOf(collector), TimeUnit.HOURS.toMillis(6), 30_000L);
            bind(collector, () -> Collections.singleton(Metric.of("value_a", 42, Metric.Type.GAUGE)), "src");
            invokeCollect(collector);

            InspectionHistory history = new InspectionHistory();
            setField(history, "collector", collector);
            Map<String, Object> body = history.inspection(0, System.currentTimeMillis() + 1000, "zh");
            Assert.assertTrue((Long) body.get("collectedAt") > 0);
            Assert.assertEquals(body.get("intervalMillis"), 30_000L);
            Assert.assertEquals(body.get("retentionMillis"), TimeUnit.HOURS.toMillis(6));
            List<Map<String, Object>> items = InspectionHistory.itemsOf(body.get("items"));
            Assert.assertEquals(items.size(), 1);
            Map<String, Object> item = items.get(0);
            Assert.assertEquals(item.get("count"), 1);
            Assert.assertEquals(item.get("last"), 42d);
            Assert.assertTrue((Long) item.get("lastAt") > 0);
            Assert.assertTrue(item.containsKey("title"), "实时巡检必须带标题");
            Assert.assertFalse(body.containsKey("series"), "巡检不回历史点");
        } finally {
            workers.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ 构造与驱动

    private static InspectionHistory newHistory() throws Exception {
        HistoryMetricsCollector collector = new HistoryMetricsCollector();
        setField(collector, "intervalMillis", INTERVAL);
        setField(collector, "retentionMillis", RETENTION);
        // 容量 3616 个点/序列：容纳全部用例的点数，且落在总点数预算内
        RESET.invoke(storeOf(collector), RETENTION, INTERVAL);
        InspectionHistory history = new InspectionHistory();
        setField(history, "collector", collector);
        return history;
    }

    private static HistorySeriesStore storeOf(InspectionHistory history) throws Exception {
        return storeOf((HistoryMetricsCollector) getField(history, "collector"));
    }

    private static HistorySeriesStore storeOf(HistoryMetricsCollector collector) throws Exception {
        return (HistorySeriesStore) getField(collector, "store");
    }

    private static void appendSeries(InspectionHistory history, int count) throws Exception {
        HistorySeriesStore store = storeOf(history);
        for (int i = 0; i < count; i++) {
            Set<Metric> metrics = Collections.singleton(Metric.of(METRIC, i, Metric.Type.GAUGE));
            APPEND.invoke(store, BASE + i * INTERVAL, Collections.singletonMap(PROVIDER, metrics));
        }
    }

    private static void appendCounter(InspectionHistory history, int count, IntToDoubleFunction valueOf) throws Exception {
        HistorySeriesStore store = storeOf(history);
        for (int i = 0; i < count; i++) {
            Set<Metric> metrics = Collections.singleton(Metric.of("counter_a", valueOf.applyAsDouble(i), Metric.Type.COUNTER));
            APPEND.invoke(store, BASE + i * INTERVAL, Collections.singletonMap(PROVIDER, metrics));
        }
    }

    private static List<Map<String, Object>> items(InspectionHistory history, long from, long to) {
        return InspectionHistory.itemsOf(history.inspection(from, to, "zh").get("items"));
    }

    private static Map<String, Object> onlyItem(InspectionHistory history, long from, long to) {
        List<Map<String, Object>> items = items(history, from, to);
        Assert.assertEquals(items.size(), 1, "窗口内应只有一条序列");
        return items.get(0);
    }

    private static void bind(HistoryMetricsCollector collector, MetricProvider provider, String id) throws Exception {
        Method bind = HistoryMetricsCollector.class.getDeclaredMethod("bindMetricProvider", MetricProvider.class, Map.class);
        bind.setAccessible(true);
        bind.invoke(collector, provider, Collections.singletonMap(MetricProvider.PROVIDER_ID, id));
    }

    private static void invokeCollect(HistoryMetricsCollector collector) throws Exception {
        Method collect = HistoryMetricsCollector.class.getDeclaredMethod("collect");
        collect.setAccessible(true);
        collect.invoke(collector);
    }

    private static Logger loggerStub() {
        return (Logger) Proxy.newProxyInstance(InspectionHistoryTest.class.getClassLoader(),
                new Class<?>[]{Logger.class}, (proxy, method, args) -> {
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("equals".equals(method.getName())) return proxy == args[0];
                    if ("toString".equals(method.getName())) return "logger-stub";
                    return null;
                });
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}