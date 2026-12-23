package qingzhou.monitor.history;

import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 通用风险判定：按「类型 + 名称词 + 语义标签 + 配对上限」归族，阈值按族统一。
 * 只验证各族代表场景与前置条件（运行时长不足不判趋势、采样不足、计数重置），不逐指标断言。
 */
public class InspectionEvaluatorTest {
    private static final long TO = 1_700_000_000_000L;
    private static final long WINDOW = 6 * 3_600_000L;
    private static final long INTERVAL = 5_000L;
    private static final int POINTS = (int) (WINDOW / INTERVAL);
    private static final int BUCKETS = HistorySeriesStore.BUCKETS;

    @Test
    public void percent_sustainedAboveCritical_isCritical() {
        Map<String, Object> item = gauge("cpu_usage_percent", 97, 97, flat(97), flat(97));
        evaluate(item);
        Assert.assertEquals(item.get("level"), "critical");
        Assert.assertEquals(item.get("rule"), "U1");
        Assert.assertEquals(evidence(item).get("limit"), 95d);
    }

    @Test
    public void capacity_ratioAboveCritical_isCritical() {
        // 用量与上限按「同来源 + 同标签 + 去掉用量词/上限词/单位词后的基名」配对
        Map<String, Object> used = gauge("memory_heap_used_bytes", 950, 950, flat(950), flat(950));
        Map<String, Object> max = gauge("memory_heap_max_bytes", 1000, 1000, flat(1000), flat(1000));
        evaluate(used, max);
        Assert.assertEquals(used.get("level"), "critical");
        Assert.assertEquals(used.get("rule"), "C1");
        // 上限序列本身不判趋势
        Assert.assertEquals(max.get("level"), "normal");
        Assert.assertNull(max.get("rule"));
    }

    @Test
    public void errorCounter_recentIncrease_isCritical() {
        Map<String, Object> item = counter("http_requests_errors_total", 10, 30, flat(1), flat(0));
        item.put("recent", 8d);
        evaluate(item);
        Assert.assertEquals(item.get("level"), "critical");
        Assert.assertEquals(item.get("rule"), "E1");
        Assert.assertEquals(evidence(item).get("tier"), "fault");
        Assert.assertEquals(evidence(item).get("window"), 20d);
    }

    @Test
    public void generalTrend_rising_isWarn() {
        Map<String, Object> item = gauge("foo_bar_baz", 100, 200, ramp(100, 200), ramp(100, 200));
        evaluate(item);
        Assert.assertEquals(item.get("level"), "warn");
        Assert.assertEquals(item.get("rule"), "G1");
        Assert.assertEquals(evidence(item).get("dir"), "up");
    }

    @Test
    public void generalTrend_uptimeShorterThanWindow_isNotJudged() {
        // 运行时长不足一个数据窗口：堆、线程、类加载都在自然爬升，趋势类规则一律不判
        Map<String, Object> item = gauge("foo_bar_baz", 100, 200, ramp(100, 200), ramp(100, 200));
        Map<String, Object> uptime = gauge("process_uptime_seconds", 0, 600, flat(50), flat(50));
        evaluate(item, uptime);
        Assert.assertEquals(item.get("level"), "normal");
        Assert.assertNull(item.get("rule"));
    }

    @Test
    public void staleLocalSeries_isWarn() {
        Map<String, Object> item = gauge("foo_bar_baz", 1, 1, flat(1), flat(1));
        item.put("lastAt", TO - 600_000L);
        evaluate(item);
        Assert.assertEquals(item.get("level"), "warn");
        Assert.assertEquals(item.get("rule"), "Q1");
        Assert.assertEquals(item.get("stale"), Boolean.TRUE);
    }

    @Test
    public void negativeValue_isCritical() {
        Map<String, Object> item = gauge("foo_bar_baz", -5, -5, flat(-5), flat(-5));
        evaluate(item);
        Assert.assertEquals(item.get("level"), "critical");
        Assert.assertEquals(item.get("rule"), "Q4");
        Assert.assertEquals(evidence(item).get("kind"), "negative");
    }

    @Test
    public void sparseSamples_isWarn() {
        // 观测期覆盖整窗但中间丢点：期望点数按整窗算
        Map<String, Object> item = gauge("foo_bar_baz", 1, 1, flat(1), flat(1));
        item.put("count", 10);
        evaluate(item);
        Assert.assertEquals(item.get("level"), "warn");
        Assert.assertEquals(item.get("rule"), "Q3");
        Assert.assertEquals(((Number) evidence(item).get("expected")).intValue(), POINTS);
    }

    @Test
    public void freshStart_fewSamples_isNotWarn() {
        // 平台刚启动：6 个采样覆盖 5 个采集间隔，期望点数 5，不算采样不足
        Map<String, Object> item = gauge("foo_bar_baz", 1, 1, flat(1), flat(1));
        item.put("count", 6);
        item.put("firstAt", TO - 5 * INTERVAL);
        evaluate(item);
        Assert.assertEquals(item.get("level"), "normal");
        Assert.assertNull(item.get("rule"));
    }

    @Test
    public void counterReset_isWarn() {
        Map<String, Object> item = counter("foo_bar_total", 0, 5, flat(0), flat(0));
        item.put("resets", 2);
        evaluate(item);
        Assert.assertEquals(item.get("level"), "warn");
        Assert.assertEquals(item.get("rule"), "Q5");
        Assert.assertEquals(evidence(item).get("restart"), Boolean.FALSE);
    }

    @Test
    public void counterSpike_isWarn() {
        Double[] trend = new Double[BUCKETS];
        Arrays.fill(trend, 0, BUCKETS - 3, 1d);
        Arrays.fill(trend, BUCKETS - 3, BUCKETS, 20d);
        Map<String, Object> item = counter("foo_bar_total", 0, 69, flat(1), trend);
        evaluate(item);
        Assert.assertEquals(item.get("level"), "warn");
        Assert.assertEquals(item.get("rule"), "E2");
        Assert.assertEquals(evidence(item).get("recent15"), 60d);
        Assert.assertEquals(evidence(item).get("base15"), 3d);
    }

    @Test
    public void gcTimeRatio_isCritical() {
        // GC 耗时整窗增量 ÷ 运行时长整窗增量 > 10%
        Map<String, Object> gc = counter("jvm_gc_time_seconds_total", 0, 400, flat(10), flat(10));
        Map<String, Object> uptime = gauge("process_uptime_seconds", 0, 3600, flat(300), flat(300));
        evaluate(gc, uptime);
        Assert.assertEquals(gc.get("level"), "critical");
        Assert.assertEquals(gc.get("rule"), "J1");
        Assert.assertEquals(evidence(gc).get("gcSeconds"), 400d);
        Assert.assertEquals(evidence(gc).get("uptimeSeconds"), 3600d);
    }

    @Test
    public void failuresGauge_isCritical() {
        Map<String, Object> item = gauge("node_health_failures", 5, 5, flat(5), flat(5));
        evaluate(item);
        Assert.assertEquals(item.get("level"), "critical");
        Assert.assertEquals(item.get("rule"), "T1");
        Assert.assertEquals(evidence(item).get("kind"), "failures");
    }

    @Test
    public void settings_validValues_areAccepted() {
        InspectionHistory.Settings settings = InspectionHistory.Settings.of(settings(true, 6, 200));
        Assert.assertTrue(settings.enabled);
        Assert.assertEquals(settings.intervalHours, 6);
        Assert.assertEquals(settings.retention, 200);
        // 开关缺省按开启
        Map<String, Object> withoutSwitch = settings(true, 12, 500);
        withoutSwitch.remove("enabled");
        Assert.assertTrue(InspectionHistory.Settings.of(withoutSwitch).enabled);
    }

    @Test(expectedExceptions = IllegalArgumentException.class)
    public void settings_hoursOutOfRange_fails() {
        InspectionHistory.Settings.of(settings(true, 0, 200));
    }

    @Test(expectedExceptions = IllegalArgumentException.class)
    public void settings_hoursNotInteger_fails() {
        InspectionHistory.Settings.of(settings(true, 2.5, 200));
    }

    @Test(expectedExceptions = IllegalArgumentException.class)
    public void settings_retentionNotAllowed_fails() {
        InspectionHistory.Settings.of(settings(true, 6, 150));
    }

    // ------------------------------------------------------------------ 夹具

    @SafeVarargs
    private static void evaluate(Map<String, Object>... items) {
        InspectionEvaluator.evaluate(Arrays.asList(items),
                new InspectionEvaluator.Context(TO - WINDOW, TO, INTERVAL, TO));
    }

    private static Map<String, Object> gauge(String name, double first, double last, Double[] window, Double[] trend) {
        return series(name, "gauge", first, last, window, trend);
    }

    private static Map<String, Object> counter(String name, double first, double last, Double[] window, Double[] trend) {
        return series(name, "counter", first, last, window, trend);
    }

    private static Map<String, Object> series(String name, String type, double first, double last, Double[] window,
                                              Double[] trend) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("providerId", "test");
        item.put("metricName", name);
        item.put("name", name);
        item.put("type", type);
        item.put("labels", Collections.emptyMap());
        item.put("first", first);
        item.put("last", last);
        item.put("min", Math.min(first, last));
        item.put("max", Math.max(first, last));
        item.put("avg", (first + last) / 2);
        item.put("count", POINTS);
        item.put("firstAt", TO - WINDOW);
        item.put("lastAt", TO);
        item.put("window", window);
        item.put("trend", trend);
        if ("counter".equals(type)) {
            item.put("recent", last - first);
            item.put("resets", 0);
        }
        return item;
    }

    private static Map<String, Object> settings(boolean enabled, double intervalHours, int retention) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("enabled", enabled);
        map.put("intervalHours", intervalHours);
        map.put("retention", retention);
        return map;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> evidence(Map<String, Object> item) {
        Object evidence = item.get("evidence");
        Assert.assertTrue(evidence instanceof Map, "命中规则时必须给出依据");
        return (Map<String, Object>) evidence;
    }

    private static Double[] flat(double value) {
        Double[] buckets = new Double[BUCKETS];
        Arrays.fill(buckets, value);
        return buckets;
    }

    private static Double[] ramp(double from, double to) {
        Double[] buckets = new Double[BUCKETS];
        for (int i = 0; i < BUCKETS; i++) {
            buckets[i] = from + (to - from) * i / (BUCKETS - 1);
        }
        return buckets;
    }
}
