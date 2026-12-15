package qingzhou.monitor.history;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.monitor.api.Metric;

import java.util.Collections;
import java.util.LinkedHashSet;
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
