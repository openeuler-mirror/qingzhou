package qingzhou.monitor.history;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.monitor.MetricTextRegistry;
import qingzhou.store.Store;
import qingzhou.store.StoreFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * 巡检历史：每次巡检（定时 / 手动）判定后落盘一份完整记录，页面可查看全部保留记录。
 * <p>
 * 存储用 {@link StoreFactory} 取到的 store（默认 file 后端，一键一文件），不新增存储组件：
 * <ul>
 * <li>{@code settings}：周期巡检开关、周期（小时）、保留条数</li>
 * <li>{@code index}：记录头部数组，最新在前</li>
 * <li>{@code r-<id>}：记录正文，gzip 加 Base64，只存数值与标识，不存标题文案</li>
 * </ul>
 * 写入顺序先正文再索引；超出保留条数时删最旧记录的正文，无索引的孤儿正文顺带清理。
 * <p>
 * 取数在留存层锁内（几十毫秒），判定与落盘在锁外；定时与手动共用本组件的一把锁，不会并发执行。
 */
@Component(service = InspectionHistory.class)
public class InspectionHistory {
    private static final String STORE_NAME = "qingzhou-inspection-history";
    private static final String KEY_SETTINGS = "settings";
    private static final String KEY_INDEX = "index";
    private static final String BODY_PREFIX = "r-";

    static final int MIN_INTERVAL_HOURS = 1;
    static final int MAX_INTERVAL_HOURS = 72;
    static final int DEFAULT_INTERVAL_HOURS = 6;
    static final int DEFAULT_RETENTION = 200;
    private static final int[] RETENTION_CHOICES = {50, 100, 200, 500, 1000};

    @Reference
    private HistoryMetricsCollector collector;
    @Reference
    private StoreFactory storeFactory;
    @Reference
    private Json json;
    @Reference
    private Logger logger;

    // 巡检与读写共用一把锁：定时与手动不会并发执行，索引与正文不会被写花
    private final Object lock = new Object();
    private volatile Settings settings;

    /** 周期巡检设置：默认开启、默认周期 6 小时（等于默认留存时长）、默认保留 200 条 */
    static final class Settings {
        static final Settings DEFAULT = new Settings(true, DEFAULT_INTERVAL_HOURS, DEFAULT_RETENTION);

        final boolean enabled;
        final int intervalHours;
        final int retention;

        Settings(boolean enabled, int intervalHours, int retention) {
            this.enabled = enabled;
            this.intervalHours = intervalHours;
            this.retention = retention;
        }

        Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("enabled", enabled);
            map.put("intervalHours", intervalHours);
            map.put("retention", retention);
            return map;
        }

        /** 解析并校验；非法值抛 IllegalArgumentException，由接口回 400 */
        static Settings of(Map<?, ?> map) {
            Object enabled = map.get("enabled");
            Object hours = map.get("intervalHours");
            Object retention = map.get("retention");
            if (!(hours instanceof Number)) {
                throw new IllegalArgumentException("intervalHours must be an integer between "
                        + MIN_INTERVAL_HOURS + " and " + MAX_INTERVAL_HOURS);
            }
            int intervalHours = ((Number) hours).intValue();
            if (intervalHours < MIN_INTERVAL_HOURS || intervalHours > MAX_INTERVAL_HOURS
                    || ((Number) hours).doubleValue() != intervalHours) {
                throw new IllegalArgumentException("intervalHours must be an integer between "
                        + MIN_INTERVAL_HOURS + " and " + MAX_INTERVAL_HOURS);
            }
            if (!(retention instanceof Number)) {
                throw new IllegalArgumentException("retention must be one of 50 / 100 / 200 / 500 / 1000");
            }
            int keep = ((Number) retention).intValue();
            boolean allowed = false;
            for (int choice : RETENTION_CHOICES) {
                if (choice == keep) allowed = true;
            }
            if (!allowed) {
                throw new IllegalArgumentException("retention must be one of 50 / 100 / 200 / 500 / 1000");
            }
            return new Settings(!(enabled instanceof Boolean) || (Boolean) enabled, intervalHours, keep);
        }
    }

    Settings settings() {
        Settings current = settings;
        if (current != null) return current;
        synchronized (lock) {
            if (settings == null) {
                Settings loaded = null;
                try {
                    String text = store().get(KEY_SETTINGS);
                    if (text != null) {
                        Object parsed = json.fromJson(text, Map.class);
                        if (parsed instanceof Map) loaded = Settings.of((Map<?, ?>) parsed);
                    }
                } catch (Exception e) {
                    // 落盘的设置读不出来时按默认设置处理，不影响巡检本身
                    logger.warn("读取巡检设置失败，按默认设置处理: " + e);
                }
                settings = loaded == null ? Settings.DEFAULT : loaded;
            }
            return settings;
        }
    }

    Map<String, Object> saveSettings(Map<?, ?> body) throws Exception {
        Settings next = Settings.of(body);
        synchronized (lock) {
            store().put(KEY_SETTINGS, json.toJson(next.toMap()));
            settings = next;
        }
        return next.toMap();
    }

    /**
     * 执行一次巡检并记录：数据窗口 = 最近一个周期（不超过留存时长），判定后先写正文再更新索引。
     * 还没有任何留存数据时返回 null（不写空记录）。
     */
    Map<String, Object> record(String trigger, String lang) throws Exception {
        synchronized (lock) {
            Settings current = settings();
            long to = System.currentTimeMillis();
            long window = Math.min(TimeUnit.HOURS.toMillis(current.intervalHours), collector.retentionMillis());
            long from = to - Math.max(1, window);
            // 落盘不带标题文案：读取时按请求语言重新解析
            Map<String, Object> data = collector.inspection(from, to, null, false);
            List<Map<String, Object>> items = itemsOf(data.get("items"));
            if (items.isEmpty()) return null;

            long intervalMillis = collector.intervalMillis();
            long collectedAt = number(data.get("collectedAt"));
            InspectionEvaluator.evaluate(items,
                    new InspectionEvaluator.Context(from, to, intervalMillis, collectedAt));

            Map<String, Object> head = head(trigger == null ? "manual" : trigger, from, to, intervalMillis, data, items);
            store().put(BODY_PREFIX + head.get("id"), encode(json.toJson(items)));
            List<Map<String, Object>> index = index();
            index.add(0, head);
            while (index.size() > current.retention) {
                Map<String, Object> dropped = index.remove(index.size() - 1);
                store().delete(BODY_PREFIX + dropped.get("id"));
            }
            store().put(KEY_INDEX, json.toJson(index));
            removeOrphans(index);
            return body(head, items, lang);
        }
    }

    /** 全部保留记录的头部（最新在前）、当前设置、留存口径与最近一条的 id */
    Map<String, Object> list() throws Exception {
        synchronized (lock) {
            List<Map<String, Object>> index = index();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("records", index);
            body.put("settings", settings().toMap());
            body.put("intervalMillis", collector.intervalMillis());
            body.put("retentionMillis", collector.retentionMillis());
            body.put("latestId", index.isEmpty() ? null : index.get(0).get("id"));
            body.put("rulesVersion", InspectionEvaluator.RULES_VERSION);
            return body;
        }
    }

    /** 某次巡检的完整正文，标题按语言解析；记录不存在时返回 null */
    Map<String, Object> detail(String id, String lang) throws Exception {
        synchronized (lock) {
            Map<String, Object> head = find(id);
            if (head == null) return null;
            String text = store().get(BODY_PREFIX + id);
            if (text == null) return null;
            return body(head, readList(decode(text)), lang);
        }
    }

    /** 删除一条记录（正文与索引一起删）；记录不存在时返回 false */
    boolean delete(String id) throws Exception {
        synchronized (lock) {
            List<Map<String, Object>> index = index();
            boolean removed = false;
            for (int i = index.size() - 1; i >= 0; i--) {
                if (id.equals(String.valueOf(index.get(i).get("id")))) {
                    index.remove(i);
                    removed = true;
                }
            }
            if (!removed) return false;
            store().put(KEY_INDEX, json.toJson(index));
            store().delete(BODY_PREFIX + id);
            return true;
        }
    }

    /** 上次巡检时间（索引第一条的 at）；没有记录或读取失败时为 0，调度据此判断是否到点 */
    long lastRecordAt() {
        try {
            synchronized (lock) {
                List<Map<String, Object>> index = index();
                return index.isEmpty() ? 0 : number(index.get(0).get("at"));
            }
        } catch (Exception e) {
            logger.warn("读取巡检历史索引失败: " + e);
            return 0;
        }
    }

    // ------------------------------------------------------------------ 内部

    private Map<String, Object> head(String trigger, long from, long to, long intervalMillis,
                                     Map<String, Object> data, List<Map<String, Object>> items) {
        int critical = 0;
        int warn = 0;
        int stale = 0;
        Set<String> instances = new HashSet<>();
        for (Map<String, Object> item : items) {
            String level = String.valueOf(item.get("level"));
            if ("critical".equals(level)) critical++;
            else if ("warn".equals(level)) warn++;
            if (Boolean.TRUE.equals(item.get("stale"))) stale++;
            Object labels = item.get("labels");
            Object instance = labels instanceof Map ? ((Map<?, ?>) labels).get("instance") : null;
            instances.add(instance == null ? "" : String.valueOf(instance));
        }
        Object failed = data.get("failedProviders");
        boolean hasFailed = failed instanceof Map && !((Map<?, ?>) failed).isEmpty();
        String level = critical > 0 ? "critical" : (warn > 0 || hasFailed) ? "warn" : "normal";

        Map<String, Object> head = new LinkedHashMap<>();
        head.put("id", to + "-" + String.format("%04x", ThreadLocalRandom.current().nextInt(0x10000)));
        head.put("at", to);
        head.put("trigger", trigger);
        head.put("level", level);
        head.put("instances", instances.size());
        head.put("items", items.size());
        head.put("critical", critical);
        head.put("warn", warn);
        head.put("stale", stale);
        head.put("failedProviders", failed);
        head.put("durationMillis", data.get("durationMillis"));
        head.put("intervalMillis", intervalMillis);
        head.put("rangeFrom", from);
        head.put("rangeTo", to);
        head.put("windowHours", (to - from) / 3_600_000.0);
        head.put("rulesVersion", InspectionEvaluator.RULES_VERSION);
        return head;
    }

    /** 详情响应与实时接口同构（前端复用同一套报告构建），另带 record 头部 */
    private Map<String, Object> body(Map<String, Object> head, List<Map<String, Object>> items, String lang) {
        for (Map<String, Object> item : items) {
            String providerId = String.valueOf(item.get("providerId"));
            String metricName = String.valueOf(item.get("metricName"));
            item.put("title", MetricTextRegistry.findTitle(providerId, metricName, lang));
            item.put("help", MetricTextRegistry.findHelp(providerId, metricName, lang));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("collectedAt", head.get("at"));
        body.put("durationMillis", head.get("durationMillis"));
        body.put("failedProviders", head.get("failedProviders"));
        body.put("providers", MetricTextRegistry.providerTitles(lang));
        body.put("intervalMillis", head.get("intervalMillis"));
        body.put("retentionMillis", collector.retentionMillis());
        body.put("from", head.get("rangeFrom"));
        body.put("to", head.get("rangeTo"));
        body.put("record", head);
        body.put("items", items);
        return body;
    }

    private List<Map<String, Object>> index() throws Exception {
        String text = store().get(KEY_INDEX);
        return text == null ? new ArrayList<>() : readList(text);
    }

    private Map<String, Object> find(String id) throws Exception {
        for (Map<String, Object> head : index()) {
            if (id.equals(String.valueOf(head.get("id")))) return head;
        }
        return null;
    }

    /** 索引里没有的正文一并删除（写正文成功但更新索引失败时留下的残留） */
    private void removeOrphans(List<Map<String, Object>> index) {
        Set<String> keep = new HashSet<>();
        for (Map<String, Object> head : index) {
            keep.add(BODY_PREFIX + head.get("id"));
        }
        for (String key : store().keys()) {
            if (key.startsWith(BODY_PREFIX) && !keep.contains(key)) {
                store().delete(key);
            }
        }
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> itemsOf(Object value) {
        List<Map<String, Object>> items = new ArrayList<>();
        if (value instanceof List) {
            for (Object element : (List<?>) value) {
                if (element instanceof Map) items.add((Map<String, Object>) element);
            }
        }
        return items;
    }

    private List<Map<String, Object>> readList(String text) throws Exception {
        return itemsOf(json.fromJson(text, List.class));
    }

    private Store store() {
        return storeFactory.getStore(STORE_NAME);
    }

    private static long number(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : 0;
    }

    private static String encode(String text) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }

    private static String decode(String text) throws Exception {
        byte[] raw = Base64.getDecoder().decode(text);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(raw))) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = gzip.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
