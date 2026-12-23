package qingzhou.monitor.history;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.monitor.api.Metric;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 留存层的窗口截取与抽稀：只经 append/report 两个入口验证，不触碰包级字段与私有方法。
 * 覆盖点数上限的边界（上限-1 / 正好上限 / 上限+1）、单点窗口、窗口外无点、外部传入极大时间戳。
 */
public class HistorySeriesStoreTest {
    private static final String PROVIDER = "test";
    private static final String METRIC = "gauge_a";
    private static final long INTERVAL = 1000L;
    private static final long BASE = 1_700_000_000_000L;

    @Test
    public void report_underLimit_returnsEveryPoint() {
        HistorySeriesStore store = newStore();
        appendSeries(store, 10);
        Map<String, Object> series = onlySeries(store, BASE, BASE + 9 * INTERVAL);
        Assert.assertEquals(((long[]) series.get("times")).length, 10);
        assertPoint(series, 0, BASE, 0);
        assertPoint(series, 9, BASE + 9 * INTERVAL, 9);
    }

    @Test
    public void report_atLimit_returnsEveryPoint() {
        HistorySeriesStore store = newStore();
        appendSeries(store, 300);
        Map<String, Object> series = onlySeries(store, BASE, BASE + 299 * INTERVAL);
        Assert.assertEquals(((long[]) series.get("times")).length, 300);
        assertPoint(series, 150, BASE + 150 * INTERVAL, 150);
        assertPoint(series, 299, BASE + 299 * INTERVAL, 299);
    }

    @Test
    public void report_overLimit_capsAndKeepsBothEnds() {
        HistorySeriesStore store = newStore();
        appendSeries(store, 301);
        Map<String, Object> series = onlySeries(store, BASE, BASE + 300 * INTERVAL);
        long[] times = (long[]) series.get("times");
        Assert.assertEquals(times.length, 300);
        // 首末点必留：曲线两端不丢
        assertPoint(series, 0, BASE, 0);
        assertPoint(series, 299, BASE + 300 * INTERVAL, 300);
        // 抽稀后时间戳严格递增：末点单独锚定，不得与循环取到的点重合
        for (int i = 1; i < times.length; i++) {
            Assert.assertTrue(times[i] > times[i - 1], "times 必须严格递增，下标 " + i);
        }
    }

    @Test
    public void report_singlePoint_returnsIt() {
        HistorySeriesStore store = newStore();
        appendSeries(store, 1);
        Map<String, Object> series = onlySeries(store, BASE, BASE);
        Assert.assertEquals(((long[]) series.get("times")).length, 1);
        assertPoint(series, 0, BASE, 0);
    }

    @Test
    public void report_windowWithoutPoints_returnsNoSeries() {
        HistorySeriesStore store = newStore();
        appendSeries(store, 5);
        Assert.assertTrue(store.report(BASE + 10 * INTERVAL, BASE + 20 * INTERVAL, "zh", true).history.isEmpty());
        Assert.assertTrue(store.report(BASE - 20 * INTERVAL, BASE - 10 * INTERVAL, "zh", true).history.isEmpty());
    }

    @Test
    public void report_toMaxValue_returnsWholeBuffer() {
        HistorySeriesStore store = newStore();
        appendSeries(store, 5);
        // 请求时间戳来自外部输入，Long.MAX_VALUE 合法：上界定位不能靠 to + 1 溢出
        Assert.assertEquals(((long[]) onlySeries(store, BASE, Long.MAX_VALUE).get("times")).length, 5);
    }

    @Test
    public void append_timeRegressed_keepsPointsInOrder() {
        HistorySeriesStore store = newStore();
        appendSeries(store, 3);
        // 时钟回拨：新点的时间戳早于已有点，留存层须钳到上一轮的时间点，不能写乱逻辑顺序
        store.append(BASE + INTERVAL * 3 / 2, Collections.singletonMap(PROVIDER,
                Collections.singleton(Metric.of(METRIC, 99, Metric.Type.GAUGE))));
        long[] times = (long[]) onlySeries(store, BASE, BASE + 10 * INTERVAL).get("times");
        Assert.assertEquals(times.length, 4);
        Assert.assertEquals(Long.valueOf(times[3]), Long.valueOf(BASE + 2 * INTERVAL));
        for (int i = 1; i < times.length; i++) {
            Assert.assertTrue(times[i] >= times[i - 1], "times 必须非递减，下标 " + i);
        }
    }

    @Test(expectedExceptions = IllegalStateException.class)
    public void append_duplicateSeriesInOneRound_fails() {
        HistorySeriesStore store = newStore();
        Set<Metric> metrics = new LinkedHashSet<>();
        Collections.addAll(metrics,
                Metric.of(METRIC, 1, Metric.Type.GAUGE),
                Metric.of(METRIC, 2, Metric.Type.GAUGE));
        store.append(BASE, Collections.singletonMap(PROVIDER, metrics));
    }

    @Test(expectedExceptions = IllegalArgumentException.class)
    public void reset_retentionBeyondBudget_fails() {
        new HistorySeriesStore().reset(TimeUnit.HOURS.toMillis(72), TimeUnit.SECONDS.toMillis(5));
    }

    @Test
    public void summarize_window_returnsStats() {
        HistorySeriesStore store = newStore();
        appendSeries(store, 10); // 值依次为 0..9
        Map<String, Object> item = onlyItem(store, BASE, BASE + 9 * INTERVAL);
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
    public void summarize_partialWindow_usesPointsInsideOnly() {
        HistorySeriesStore store = newStore();
        appendSeries(store, 10);
        Map<String, Object> item = onlyItem(store, BASE + 3 * INTERVAL, BASE + 6 * INTERVAL);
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
    public void summarize_windowWithoutPoints_returnsNoItems() {
        HistorySeriesStore store = newStore();
        appendSeries(store, 5);
        Assert.assertTrue(store.summarize(BASE + 10 * INTERVAL, BASE + 20 * INTERVAL, "zh").isEmpty());
        Assert.assertTrue(store.summarize(BASE - 20 * INTERVAL, BASE - 10 * INTERVAL, "zh").isEmpty());
    }

    @Test
    public void summarize_wrappedBuffer_readsInLogicalOrder() {
        HistorySeriesStore store = newStore();
        // 容量 3616：写 3626 个点后最旧的 10 个被覆盖，窗口跨过数组末尾，统计必须按逻辑顺序读
        appendSeries(store, 3626);
        Map<String, Object> item = onlyItem(store, BASE, Long.MAX_VALUE);
        Assert.assertEquals(item.get("count"), 3616);
        Assert.assertEquals(item.get("first"), 10d);
        Assert.assertEquals(item.get("last"), 3625d);
        Assert.assertEquals(item.get("min"), 10d);
        Assert.assertEquals(item.get("max"), 3625d);
        Assert.assertEquals(item.get("firstAt"), BASE + 10 * INTERVAL);
        Assert.assertEquals(item.get("lastAt"), BASE + 3625 * INTERVAL);
    }

    @Test
    public void summarize_counter_recentIsGrowthOfLastFiveMinutes() {
        HistorySeriesStore store = newStore();
        // 累计值每秒 +1：最近 5 分钟（300 个点）的增量应为 300
        appendCounter(store, 400, i -> i);
        Map<String, Object> item = onlyItem(store, BASE, Long.MAX_VALUE);
        Assert.assertEquals(item.get("recent"), 300d);
        // 窗口不足 5 分钟：基准取窗口首值
        Assert.assertEquals(onlyItem(store, BASE + 350 * INTERVAL, BASE + 399 * INTERVAL).get("recent"), 49d);
    }

    @Test
    public void summarize_counterReset_recentIsNegative() {
        HistorySeriesStore store = newStore();
        // 计数被重置（值变小）：recent 为负，由调用方按"已重置"处理
        appendCounter(store, 20, i -> i < 10 ? 100 : 5);
        Map<String, Object> item = onlyItem(store, BASE, Long.MAX_VALUE);
        Assert.assertEquals(item.get("last"), 5d);
        Assert.assertEquals(item.get("recent"), -95d);
    }

    @Test
    public void summarize_buckets_gaugeAveragesPerBucket() {
        HistorySeriesStore store = newStore();
        appendSeries(store, 12); // 值 0..11，每秒一个点；窗口 12 秒正好 12 个桶
        Map<String, Object> item = store.summarize(BASE, BASE + 12 * INTERVAL, "zh", false, INTERVAL).get(0);
        Double[] window = (Double[]) item.get("window");
        Assert.assertEquals(window.length, HistorySeriesStore.BUCKETS);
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
    public void summarize_buckets_missingSamples_areNull() {
        HistorySeriesStore store = newStore();
        appendSeries(store, 6); // 只写前 6 个点，后 6 个桶没有采样
        Double[] window = (Double[]) store.summarize(BASE, BASE + 12 * INTERVAL, "zh", false, INTERVAL).get(0)
                .get("window");
        Assert.assertEquals(window[5].doubleValue(), 5d);
        Assert.assertNull(window[6]);
        Assert.assertNull(window[11]);
    }

    @Test
    public void summarize_buckets_counterUsesIncrement() {
        HistorySeriesStore store = newStore();
        appendCounter(store, 12, i -> i); // 每秒 +1
        Map<String, Object> item = store.summarize(BASE, BASE + 12 * INTERVAL, "zh", false, INTERVAL).get(0);
        Double[] window = (Double[]) item.get("window");
        Assert.assertEquals(window[0].doubleValue(), 0d, "窗口首点没有基准，不产生增量");
        for (int i = 1; i < window.length; i++) {
            Assert.assertEquals(window[i].doubleValue(), 1d, "桶 " + i);
        }
        Assert.assertEquals(item.get("resets"), 0);
    }

    @Test
    public void summarize_buckets_counterReset_countsReset() {
        HistorySeriesStore store = newStore();
        appendCounter(store, 12, i -> i < 6 ? 100 : 5); // 第 7 个点计数被重置，之后不再变化
        Map<String, Object> item = store.summarize(BASE, BASE + 12 * INTERVAL, "zh", false, INTERVAL).get(0);
        Assert.assertEquals(item.get("resets"), 1);
        Double[] window = (Double[]) item.get("window");
        for (int i = 0; i < window.length; i++) {
            Assert.assertEquals(window[i].doubleValue(), 0d, "重置与持平都不产生增量，桶 " + i);
        }
    }

    @Test
    public void trendBucketMillis_keepsTwoSamplesPerBucket() {
        Assert.assertEquals(HistorySeriesStore.trendBucketMillis(1000), 5 * 60 * 1000L);
        Assert.assertEquals(HistorySeriesStore.trendBucketMillis(4 * 60 * 1000L), 8 * 60 * 1000L);
    }

    private static HistorySeriesStore newStore() {
        HistorySeriesStore store = new HistorySeriesStore();
        // 容量 3616 个点/序列：容纳全部用例的点数，且落在总点数预算内
        store.reset(TimeUnit.HOURS.toMillis(1), INTERVAL);
        return store;
    }

    private static void appendSeries(HistorySeriesStore store, int count) {
        for (int i = 0; i < count; i++) {
            Set<Metric> metrics = Collections.singleton(Metric.of(METRIC, i, Metric.Type.GAUGE));
            store.append(BASE + i * INTERVAL, Collections.singletonMap(PROVIDER, metrics));
        }
    }

    private static void appendCounter(HistorySeriesStore store, int count, java.util.function.IntToDoubleFunction valueOf) {
        for (int i = 0; i < count; i++) {
            Set<Metric> metrics = Collections.singleton(Metric.of("counter_a", valueOf.applyAsDouble(i), Metric.Type.COUNTER));
            store.append(BASE + i * INTERVAL, Collections.singletonMap(PROVIDER, metrics));
        }
    }

    private static Map<String, Object> onlyItem(HistorySeriesStore store, long from, long to) {
        List<Map<String, Object>> items = store.summarize(from, to, "zh");
        Assert.assertEquals(items.size(), 1, "窗口内应只有一条序列");
        return items.get(0);
    }

    private static Map<String, Object> onlySeries(HistorySeriesStore store, long from, long to) {
        HistorySeriesStore.Report report = store.report(from, to, "zh", true);
        Assert.assertTrue(report.history.size() == 1, "窗口内应只有一条序列");
        return report.history.get(0);
    }

    private static void assertPoint(Map<String, Object> series, int index, long time, double value) {
        Assert.assertEquals(Long.valueOf(((long[]) series.get("times"))[index]), Long.valueOf(time),
                "时间戳下标 " + index);
        Assert.assertEquals(Double.valueOf(((double[]) series.get("values"))[index]), Double.valueOf(value),
                "数值下标 " + index);
    }
}
