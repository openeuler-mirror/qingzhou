package qingzhou.monitor.ai;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.json.impl.JsonImpl;
import qingzhou.logger.Logger;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.history.HistoryMetricsCollector;
import qingzhou.monitor.history.HistorySeriesStore;
import qingzhou.monitor.inspection.InspectionService;
import qingzhou.store.impl.StoreFactoryImpl;

/**
 * 系统巡检历史工具：真实落盘一条巡检记录后经工具读取，验证只读引用原判定、按应用/编号/时间筛选、
 * 来源与引用状态标注、展开限额与缺失正文处理。不起 OSGi 容器，反射注入依赖。
 */
public class InspectionToolTest {
    private static final long INTERVAL = 1000L;
    private static final long RETENTION = TimeUnit.HOURS.toMillis(1);
    private static final Method RESET;
    private static final Method APPEND;
    private static final Method RECORD;
    private static final Method DELETE;
    private static final Method LAST_RECORD_AT;

    static {
        try {
            RESET = HistorySeriesStore.class.getDeclaredMethod("reset", long.class, long.class);
            RESET.setAccessible(true);
            APPEND = HistorySeriesStore.class.getDeclaredMethod("append", long.class, Map.class);
            APPEND.setAccessible(true);
            RECORD = InspectionService.class.getDeclaredMethod("record", String.class, String.class);
            RECORD.setAccessible(true);
            DELETE = InspectionService.class.getDeclaredMethod("delete", Collection.class);
            DELETE.setAccessible(true);
            LAST_RECORD_AT = InspectionService.class.getDeclaredMethod("lastRecordAt");
            LAST_RECORD_AT.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static String idOf(Map<String, Object> recorded) {
        return String.valueOf(map(recorded.get("record")).get("id"));
    }

    private static long lastRecordAt(InspectionService service) throws Exception {
        try {
            return (Long) LAST_RECORD_AT.invoke(service);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception) throw (Exception) e.getCause();
            throw e;
        }
    }

    @Test
    public void deleteBatch_countsExistingIdsOnly_andClearingAllPausesSchedule() throws Exception {
        Fixture f = new Fixture();
        f.appendLabeled("appA", "m1", 10);
        String first = idOf(record(f.service));
        f.appendLabeled("appA", "m1", 10);
        String second = idOf(record(f.service));
        long before = System.currentTimeMillis();

        int deleted = (Integer) DELETE.invoke(f.service, Arrays.asList(first, "not-exist"));
        Assert.assertEquals(deleted, 1);
        Assert.assertEquals(listOf(f.service.listRecords().get("records")).size(), 1);
        Assert.assertEquals(listOf(f.service.listRecords().get("records")).get(0).get("id"), second);
        Assert.assertTrue(lastRecordAt(f.service) > 0, "还有记录时按最近一条的巡检时间算");

        // 全部删除：调度起点改为清空时刻，不会因为「没有记录」被当成从未巡检过而立刻补一条
        Assert.assertEquals((Integer) DELETE.invoke(f.service, Collections.singletonList(second)), Integer.valueOf(1));
        long clearedAt = lastRecordAt(f.service);
        Assert.assertTrue(clearedAt >= before && clearedAt <= System.currentTimeMillis());
        Assert.assertEquals((Integer) DELETE.invoke(f.service, Collections.singletonList(second)), Integer.valueOf(0));
    }

    // record 为包级写操作，跨包经反射调用，不为测试开放写 API
    @SuppressWarnings("unchecked")
    private static Map<String, Object> record(InspectionService service) throws Exception {
        try {
            return (Map<String, Object>) RECORD.invoke(service, "manual", "zh");
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception) throw (Exception) e.getCause();
            throw e;
        }
    }

    @Test
    public void invoke_noFilter_returnsOriginalJudgmentWithSource() throws Exception {
        Fixture f = new Fixture();
        f.appendLabeled("appA", "m1", 10);
        record(f.service);

        Map<String, Object> result = f.invoke(Collections.emptyMap());
        Map<String, Object> coverage = map(result.get("coverage"));
        Assert.assertEquals(coverage.get("matchedRecords"), 1);
        List<Map<String, Object>> records = listOf(result.get("records"));
        Assert.assertEquals(records.size(), 1);
        Map<String, Object> record = records.get(0);
        Assert.assertEquals(record.get("citationStatus"), "已读取");
        Assert.assertEquals(record.get("expanded"), true);
        Map<String, Object> source = map(record.get("source"));
        Assert.assertEquals(source.get("store"), "qingzhou-inspection-history");
        Assert.assertTrue(String.valueOf(source.get("key")).startsWith("r-"));
        List<Map<String, Object>> items = listOf(record.get("items"));
        Assert.assertFalse(items.isEmpty());
        Assert.assertTrue(items.get(0).containsKey("level"), "必须透传历史报告的原判定");
    }

    @Test
    public void invoke_filterByApp_keepsOnlyMatchingItems() throws Exception {
        Fixture f = new Fixture();
        f.appendLabeled("appA", "m1", 10);
        f.appendLabeled("appB", "m2", 10);
        record(f.service);

        Map<String, Object> result = f.invoke(Collections.singletonMap("app", "appA"));
        List<Map<String, Object>> items = listOf(listOf(result.get("records")).get(0).get("items"));
        Assert.assertFalse(items.isEmpty());
        for (Map<String, Object> item : items) {
            Assert.assertEquals(map(item.get("labels")).get("app"), "appA");
        }
    }

    @Test
    public void invoke_recordId_selectsSingleRecord() throws Exception {
        Fixture f = new Fixture();
        f.appendLabeled("appA", "m1", 10);
        Map<String, Object> first = record(f.service);
        f.appendLabeled("appA", "m1", 10);
        record(f.service);
        String firstId = String.valueOf(map(first.get("record")).get("id"));

        Map<String, Object> result = f.invoke(Collections.singletonMap("recordId", firstId));
        List<Map<String, Object>> records = listOf(result.get("records"));
        Assert.assertEquals(records.size(), 1);
        Assert.assertEquals(records.get(0).get("id"), firstId);
    }

    @Test
    public void invoke_limit_marksRemainingUnexpanded() throws Exception {
        Fixture f = new Fixture();
        f.appendLabeled("appA", "m1", 10);
        record(f.service);
        f.appendLabeled("appA", "m1", 10);
        record(f.service);
        f.appendLabeled("appA", "m1", 10);
        record(f.service);

        Map<String, Object> result = f.invoke(Collections.singletonMap("limit", 1));
        List<Map<String, Object>> records = listOf(result.get("records"));
        Assert.assertEquals(records.size(), 3);
        Assert.assertEquals(records.get(0).get("citationStatus"), "已读取");
        Assert.assertEquals(records.get(1).get("citationStatus"), "正文未展开");
        Assert.assertEquals(records.get(2).get("citationStatus"), "正文未展开");
        Assert.assertEquals(map(result.get("coverage")).get("expandedRecords"), 1);
    }

    @Test
    public void invoke_missingBody_marksMissing() throws Exception {
        Fixture f = new Fixture();
        f.appendLabeled("appA", "m1", 10);
        Map<String, Object> recorded = record(f.service);
        String id = String.valueOf(map(recorded.get("record")).get("id"));
        f.store.delete("r-" + id); // 模拟正文缺失/无法读取

        Map<String, Object> result = f.invoke(Collections.emptyMap());
        Map<String, Object> record = listOf(result.get("records")).get(0);
        Assert.assertEquals(record.get("citationStatus"), "缺失/未读取");
        Assert.assertEquals(record.get("expanded"), false);
    }

    // ------------------------------------------------------------------ 夹具

    private static final class Fixture {
        final InspectionService service;
        final InspectionTool tool;
        final JsonImpl json;
        final qingzhou.store.Store store;
        final long now = System.currentTimeMillis();

        Fixture() throws Exception {
            HistoryMetricsCollector collector = new HistoryMetricsCollector();
            setField(collector, "intervalMillis", INTERVAL);
            setField(collector, "retentionMillis", RETENTION);
            HistorySeriesStore seriesStore = (HistorySeriesStore) getField(collector, "store");
            RESET.invoke(seriesStore, RETENTION, INTERVAL);

            json = new JsonImpl();
            json.init();
            StoreFactoryImpl storeFactory = new StoreFactoryImpl();
            Map<String, String> config = new HashMap<>();
            config.put("store", "memory");
            storeFactory.init(config);
            store = storeFactory.getStore("qingzhou-inspection-history");

            service = new InspectionService();
            setField(service, "collector", collector);
            setField(service, "storeFactory", storeFactory);
            setField(service, "json", json);
            setField(service, "logger", loggerStub());

            tool = new InspectionTool();
            setField(tool, "json", json);
            setField(tool, "service", service);
        }

        void appendLabeled(String app, String model, int count) throws Exception {
            HistorySeriesStore seriesStore = (HistorySeriesStore) getField(
                    getField(service, "collector"), "store");
            for (int i = 0; i < count; i++) {
                Map<String, String> labels = new LinkedHashMap<>();
                labels.put("app", app);
                labels.put("model", model);
                labels.put("field", "f1");
                Set<Metric> metrics = Collections.singleton(
                        Metric.of("monitor_value", i, Metric.Type.GAUGE, labels));
                APPEND.invoke(seriesStore, now - (count - 1 - i) * INTERVAL,
                        Collections.singletonMap("app", metrics));
            }
        }

        Map<String, Object> invoke(Map<String, Object> args) throws Exception {
            return map(json.fromJson(tool.invoke(args), Map.class));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOf(Object value) {
        List<Map<String, Object>> items = new ArrayList<>();
        if (value instanceof List) {
            for (Object element : (List<?>) value) {
                if (element instanceof Map) items.add((Map<String, Object>) element);
            }
        }
        return items;
    }

    private static Logger loggerStub() {
        return (Logger) Proxy.newProxyInstance(InspectionToolTest.class.getClassLoader(),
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