package qingzhou.monitor.history;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.logger.Logger;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 采集器的状态发布与 busy 防叠约束：快照与留存必须同轮一致，防叠按实例身份而非名字/哈希。
 * 不起 OSGi 容器与调度器：反射注入 workers/logger 后直接调用 collect。
 */
public class HistoryMetricsCollectorTest {

    @Test
    public void history_beforeFirstCollect_isEmpty() throws Exception {
        HistoryMetricsCollector collector = newCollector();
        try {
            Map<String, Object> body = collector.history(0, System.currentTimeMillis() + 1000, "zh", true);
            Assert.assertEquals(body.get("collectedAt"), 0L);
            Assert.assertTrue(((List<?>) body.get("current")).isEmpty());
            Assert.assertTrue(((List<?>) body.get("series")).isEmpty());
            Assert.assertTrue(((Map<?, ?>) body.get("failedProviders")).isEmpty());
        } finally {
            shutdown(collector);
        }
    }

    @Test
    public void collect_publishesSnapshotConsistentWithSeries() throws Exception {
        HistoryMetricsCollector collector = newCollector();
        try {
            bind(collector, new StubProvider(metrics("value_a", 42)), "src");
            invokeCollect(collector);
            Map<String, Object> body = collector.history(0, System.currentTimeMillis() + 1000, "zh", true);
            Assert.assertTrue((Long) body.get("collectedAt") > 0);
            Assert.assertTrue((Long) body.get("durationMillis") >= 0);
            // 快照发布时留存必须已写入：current 非空即证明 append 先于快照可见
            Assert.assertEquals(((List<?>) body.get("current")).size(), 1, "current 不得为空");
            Assert.assertFalse(((List<?>) body.get("series")).isEmpty());
            Assert.assertTrue(((Map<?, ?>) body.get("failedProviders")).isEmpty());
        } finally {
            shutdown(collector);
        }
    }

    @Test
    public void history_withoutHistory_returnsCurrentOnly() throws Exception {
        HistoryMetricsCollector collector = newCollector();
        try {
            bind(collector, new StubProvider(metrics("value_a", 42)), "src");
            invokeCollect(collector);
            Map<String, Object> body = collector.history(0, System.currentTimeMillis() + 1000, "zh", false);
            Assert.assertEquals(((List<?>) body.get("current")).size(), 1);
            Assert.assertTrue(((List<?>) body.get("series")).isEmpty());
        } finally {
            shutdown(collector);
        }
    }

    @Test
    public void busyGuard_skipsOnlyTheRunningInstance() throws Exception {
        HistoryMetricsCollector collector = newCollector();
        try {
            StubProvider busy = new StubProvider(metrics("value_a", 1));
            StubProvider other = new StubProvider(metrics("value_b", 2));
            bind(collector, busy, "dup");
            bind(collector, other, "dup"); // 同 id 的不同实例：防叠只针对正在采集的那一个
            runningSet(collector).add(busy); // 模拟上一轮超时残留
            invokeCollect(collector);
            Map<String, Object> body = collector.history(0, System.currentTimeMillis() + 1000, "zh", true);
            Assert.assertEquals(((Map<?, ?>) body.get("failedProviders")).get("dup"), "busy");
            List<?> current = (List<?>) body.get("current");
            Assert.assertEquals(current.size(), 1, "同 id 的另一实例不得被误判 busy");
            Assert.assertTrue(String.valueOf(((Map<?, ?>) current.get(0)).get("name")).contains("value_b"));
        } finally {
            shutdown(collector);
        }
    }

    @Test
    public void inspection_afterCollect_returnsStatsWithRetentionScope() throws Exception {
        HistoryMetricsCollector collector = newCollector();
        try {
            setField(collector, "intervalMillis", 30_000L);
            setField(collector, "retentionMillis", TimeUnit.HOURS.toMillis(6));
            bind(collector, new StubProvider(metrics("value_a", 42)), "src");
            invokeCollect(collector);
            Map<String, Object> body = collector.inspection(0, System.currentTimeMillis() + 1000, "zh");
            Assert.assertTrue((Long) body.get("collectedAt") > 0);
            Assert.assertEquals(body.get("intervalMillis"), 30_000L);
            Assert.assertEquals(body.get("retentionMillis"), TimeUnit.HOURS.toMillis(6));
            List<?> items = (List<?>) body.get("items");
            Assert.assertEquals(items.size(), 1);
            Map<?, ?> item = (Map<?, ?>) items.get(0);
            Assert.assertEquals(item.get("count"), 1);
            Assert.assertEquals(item.get("last"), 42d);
            Assert.assertTrue((Long) item.get("lastAt") > 0);
            Assert.assertFalse(body.containsKey("series"), "巡检不回历史点");
        } finally {
            shutdown(collector);
        }
    }

    @Test
    public void stop_resetsSnapshotAndSeries() throws Exception {
        HistoryMetricsCollector collector = newCollector();
        bind(collector, new StubProvider(metrics("value_a", 42)), "src");
        invokeCollect(collector);
        collector.stop();
        Map<String, Object> body = collector.history(0, System.currentTimeMillis() + 1000, "zh", true);
        Assert.assertEquals(body.get("collectedAt"), 0L);
        Assert.assertTrue(((List<?>) body.get("current")).isEmpty());
        Assert.assertTrue(((List<?>) body.get("series")).isEmpty());
    }

    private static HistoryMetricsCollector newCollector() throws Exception {
        HistoryMetricsCollector collector = new HistoryMetricsCollector();
        setField(collector, "logger", Proxy.newProxyInstance(
                HistoryMetricsCollectorTest.class.getClassLoader(), new Class<?>[]{Logger.class},
                (proxy, method, args) -> {
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("equals".equals(method.getName())) return proxy == args[0];
                    if ("toString".equals(method.getName())) return "logger-stub";
                    return null;
                }));
        setField(collector, "workers", Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "test-metrics-provider");
            thread.setDaemon(true);
            return thread;
        }));
        // 与 start() 同口径初始化留存容量；不起调度器，collect 由用例直接驱动
        ((HistorySeriesStore) getField(collector, "store")).reset(
                TimeUnit.HOURS.toMillis(6), TimeUnit.SECONDS.toMillis(30));
        return collector;
    }

    private static void bind(HistoryMetricsCollector collector, MetricProvider provider, String id) {
        collector.bindMetricProvider(provider, Collections.singletonMap(MetricProvider.PROVIDER_ID, id));
    }

    private static Set<Metric> metrics(String name, long value) {
        return Collections.singleton(Metric.of(name, value, Metric.Type.GAUGE));
    }

    private static void invokeCollect(HistoryMetricsCollector collector) throws Exception {
        Method collect = HistoryMetricsCollector.class.getDeclaredMethod("collect");
        collect.setAccessible(true);
        collect.invoke(collector);
    }

    @SuppressWarnings("unchecked")
    private static Set<MetricProvider> runningSet(HistoryMetricsCollector collector) throws Exception {
        return (Set<MetricProvider>) getField(collector, "running");
    }

    private static void shutdown(HistoryMetricsCollector collector) throws Exception {
        ((ExecutorService) getField(collector, "workers")).shutdownNow();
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

    private static final class StubProvider implements MetricProvider {
        private final Set<Metric> metrics;

        private StubProvider(Set<Metric> metrics) {
            this.metrics = metrics;
        }

        @Override
        public Set<Metric> collectMetrics() {
            return metrics;
        }
    }
}