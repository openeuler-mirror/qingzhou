package qingzhou.monitor.inspection;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.monitor.MetricTextRegistry;
import qingzhou.monitor.history.HistoryMetricsCollector;
import qingzhou.monitor.history.HistorySeriesStore;
import qingzhou.store.Store;
import qingzhou.store.StoreFactory;

/**
 * 巡检服务：实时巡检计算、周期设置与历史记录存取。每次巡检（定时 / 手动）判定后落盘一份完整记录，页面可查看全部保留记录。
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
@Component(service = InspectionService.class)
public class InspectionService {
    public static final String STORE_NAME = "qingzhou-inspection-history";
    private static final String KEY_SETTINGS = "settings";
    private static final String KEY_INDEX = "index";
    public static final String BODY_PREFIX = "r-";

    // 巡检统计里"最近是否仍在增长"的观察窗口：累计型序列的 recent 取末值与该窗口起点值之差
    private static final long RECENT_MILLIS = 5 * 60 * 1000L;
    // 分桶数：趋势（最近 1 小时）与数据窗口各 12 桶，判定器按桶算持续性、斜率与显著性
    static final int BUCKETS = 12;
    // 趋势桶宽：默认 5 分钟；采集间隔超过 2.5 分钟时取 2 × 间隔，保证每桶至少两个采样点
    static final long TREND_BUCKET_MILLIS = 5 * 60 * 1000L;

    static final int MIN_INTERVAL_HOURS = 1;
    static final int MAX_INTERVAL_HOURS = 72;
    static final int DEFAULT_INTERVAL_HOURS = 6;
    static final int DEFAULT_RETENTION = 200;
    private static final List<Integer> RETENTION_CHOICES = Arrays.asList(50, 100, 200, 500, 1000);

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
    // 记录被全部删除的时刻（0 表示没有删过）：调度据此等满一个周期再巡检，不会因为没有记录就立刻补上一条
    private volatile long clearedAt;

    /**
     * 周期巡检设置：默认开启、默认周期 6 小时（等于默认留存时长）、默认保留 200 条
     */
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

        /**
         * 解析并校验；非法值抛 IllegalArgumentException，由接口回 400
         */
        static Settings of(Map<?, ?> map) {
            String hoursError = "intervalHours must be an integer between " + MIN_INTERVAL_HOURS + " and " + MAX_INTERVAL_HOURS;
            int intervalHours = intOf(map.get("intervalHours"), hoursError);
            if (intervalHours < MIN_INTERVAL_HOURS || intervalHours > MAX_INTERVAL_HOURS) {
                throw new IllegalArgumentException(hoursError);
            }
            String retentionError = "retention must be one of " + RETENTION_CHOICES;
            int retention = intOf(map.get("retention"), retentionError);
            if (!RETENTION_CHOICES.contains(retention)) {
                throw new IllegalArgumentException(retentionError);
            }
            Object enabled = map.get("enabled");
            return new Settings(!(enabled instanceof Boolean) || (Boolean) enabled, intervalHours, retention);
        }

        // 取整数值：非数字或含小数部分即按非法抛错，错误文案由调用方给定
        private static int intOf(Object value, String error) {
            if (!(value instanceof Number) || ((Number) value).doubleValue() != ((Number) value).intValue()) {
                throw new IllegalArgumentException(error);
            }
            return ((Number) value).intValue();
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
     * 各序列在 [from, to] 内的统计：点数、首末时间与数值、最小、最大、平均，另加两组分桶。
     * 累计型序列另给 recent（末值减去 RECENT_MILLIS 之前的值，窗口不足该时长时取窗口首值）与 resets（整窗内计数下降次数），状态型不给。
     * 窗口内无点的序列不出现。须在 collector.read 的留存锁内调用（与状态快照同锁），时间点以留存层自身为准。
     * withText 为 false 时不带标题与说明（历史记录只存数值与标识，读取时按语言重新解析）。
     */
    private static List<Map<String, Object>> summarize(HistorySeriesStore store, long from, long to,
                                                       String lang, boolean withText, long intervalMillis) {
        long windowWidth = Math.max(1, (to - from) / BUCKETS);
        // 趋势桶覆盖最近一小时；数据窗口不足一小时时与窗口同范围（周期 1 小时时两组桶完全相同）
        long trendFrom = Math.max(from, to - trendBucketMillis(intervalMillis) * BUCKETS);
        long trendWidth = Math.max(1, (to - trendFrom) / BUCKETS);

        List<Map<String, Object>> items = new ArrayList<>();
        // 序列在留存锁内共享：整个统计期间不会被采集线程并发改写
        store.forEachSeries(item -> {
            int first = item.firstIndexAtOrAfter(from);
            int last = item.lastIndexAtOrBefore(to);
            if (first > last) return;

            boolean counter = "counter".equals(item.type);
            // 按物理槽位连续遍历：窗口最多跨数组末尾一次，分两段读。
            // 不逐点走 valueAt(i)：每个点省掉两次取模，巡检要扫全量点，差别是数倍
            int count = last - first + 1;
            double min = Double.POSITIVE_INFINITY;
            double max = Double.NEGATIVE_INFINITY;
            double sum = 0;
            double[] windowSum = new double[BUCKETS];
            int[] windowCount = new int[BUCKETS];
            boolean[] windowHas = new boolean[BUCKETS];
            double[] trendSum = new double[BUCKETS];
            int[] trendCount = new int[BUCKETS];
            boolean[] trendHas = new boolean[BUCKETS];
            double previous = Double.NaN;
            int resets = 0;
            int remaining = count;
            int slot = (item.head + first) % item.times.length;
            while (remaining > 0) {
                int run = Math.min(remaining, item.times.length - slot);
                for (int end = slot + run; slot < end; slot++) {
                    double value = item.values[slot];
                    long time = item.times[slot];
                    if (value < min) min = value;
                    if (value > max) max = value;
                    sum += value;

                    // 分桶与统计同一趟遍历完成：gauge 累加桶内均值，累计型累加桶内增量
                    double contribution = value;
                    if (counter) {
                        if (Double.isNaN(previous)) {
                            contribution = 0; // 窗口首点没有基准，不产生增量
                        } else {
                            double delta = value - previous;
                            if (delta < 0) {
                                // 计数被重置：只累加其后的增量，本次下降不计入
                                resets++;
                                delta = 0;
                            }
                            contribution = delta;
                        }
                        previous = value;
                    }
                    int windowIndex = bucketIndex(time, from, windowWidth);
                    windowSum[windowIndex] += contribution;
                    windowCount[windowIndex]++;
                    windowHas[windowIndex] = true;
                    if (time >= trendFrom) {
                        int trendIndex = bucketIndex(time, trendFrom, trendWidth);
                        trendSum[trendIndex] += contribution;
                        trendCount[trendIndex]++;
                        trendHas[trendIndex] = true;
                    }
                }
                remaining -= run;
                slot = 0; // 跨过数组末尾后从头继续
            }

            double firstValue = item.valueAt(first);
            double lastValue = item.valueAt(last);
            Map<String, Object> entry = HistorySeriesStore.describe(item, "first", firstValue, lang, withText);
            entry.put("last", lastValue);
            entry.put("count", count);
            entry.put("firstAt", item.timeAt(first));
            entry.put("lastAt", item.timeAt(last));
            entry.put("min", min);
            entry.put("max", max);
            entry.put("avg", sum / count);
            // 读取历史记录时按语言重新解析标题与来源名
            entry.put("providerId", item.providerId);
            entry.put("metricName", item.metricName);
            entry.put("window", buckets(windowSum, windowCount, windowHas, counter));
            entry.put("trend", buckets(trendSum, trendCount, trendHas, counter));
            if (counter) {
                // 序列只有 5 分钟内的点时上界定位返回 -1，取窗口首值作基准
                int base = Math.max(first, item.lastIndexAtOrBefore(item.timeAt(last) - RECENT_MILLIS));
                entry.put("recent", lastValue - item.valueAt(base));
                entry.put("resets", resets);
            }
            items.add(entry);
        });
        return items;
    }

    /**
     * 趋势桶宽：默认 5 分钟；采集间隔超过 2.5 分钟时取 2 × 间隔，保证每桶至少两个采样点。
     */
    static long trendBucketMillis(long intervalMillis) {
        return Math.max(TREND_BUCKET_MILLIS, intervalMillis * 2);
    }


    private static int bucketIndex(long time, long start, long width) {
        int index = (int) ((time - start) / width);
        if (index < 0) return 0;
        if (index >= BUCKETS) return BUCKETS - 1;
        return index;
    }

    /**
     * 桶值：gauge 取桶内均值，累计型取桶内增量；缺采样的桶为 null。保留 4 位有效数字以控制报文与落盘体积。
     */
    private static Double[] buckets(double[] sum, int[] count, boolean[] has, boolean counter) {
        Double[] values = new Double[BUCKETS];
        for (int i = 0; i < BUCKETS; i++) {
            if (!has[i]) {
                values[i] = null;
                continue;
            }
            values[i] = round(counter ? sum[i] : sum[i] / count[i]);
        }
        return values;
    }

    private static double round(double value) {
        if (value == 0 || !Double.isFinite(value)) return value;
        double scale = Math.pow(10, 3 - (int) Math.floor(Math.log10(Math.abs(value))));
        return Math.round(value * scale) / scale;
    }

    /**
     * 执行一次巡检并记录：数据窗口 = 最近一个周期（不超过留存时长），判定后先写正文再更新索引。
     * 还没有任何留存数据时返回 null（不写空记录）。
     */
    Map<String, Object> record(String trigger, String lang) throws Exception {
        synchronized (lock) {
            Settings current = settings();
            long intervalMillis = collector.intervalMillis();
            long to = System.currentTimeMillis();
            long window = Math.min(TimeUnit.HOURS.toMillis(current.intervalHours), collector.retentionMillis());
            long from = to - Math.max(1, window);
            // 落盘不带标题文案：读取时按请求语言重新解析
            Map<String, Object> data = report(from, to, null, false);
            List<Map<String, Object>> items = itemsOf(data.get("items"));
            if (items.isEmpty()) return null;

            long collectedAt = number(data.get("collectedAt"));
            InspectionEvaluator.evaluate(items,
                    new InspectionEvaluator.Context(from, to, intervalMillis, collectedAt));

            Map<String, Object> head = recordHead(trigger == null ? "manual" : trigger, from, to, intervalMillis, data, items);
            store().put(BODY_PREFIX + head.get("id"), encode(json.toJson(items)));
            List<Map<String, Object>> index = index();
            index.add(0, head);
            while (index.size() > current.retention) {
                Map<String, Object> dropped = index.remove(index.size() - 1);
                store().delete(BODY_PREFIX + dropped.get("id"));
            }
            store().put(KEY_INDEX, json.toJson(index));
            removeOrphans(index);
            return reportBody(head, items, lang);
        }
    }

    /**
     * 系统巡检页面的数据：最近一次采集状态，以及各序列在时间范围内的统计（见 summarize）。
     * 统计在请求时一次算完，不新增采集与存储；判定与展示由页面负责。
     */
    Map<String, Object> report(long from, long to, String lang) {
        return report(from, to, lang, true);
    }

    /**
     * 系统巡检页面的数据：最近一次采集状态，以及各序列在时间范围内的统计与分桶（见 summarize）。
     * 统计在请求时一次算完，不新增采集与存储；判定由 InspectionEvaluator 完成。
     * withText 为 false 时不带标题与说明，供巡检历史落盘（读取时按语言重新解析）。
     */
    Map<String, Object> report(long from, long to, String lang, boolean withText) {
        long intervalMillis = collector.intervalMillis();
        long retentionMillis = collector.retentionMillis();
        // 窗口不超过留存时长：更早的采样已被留存策略丢弃，窗口按留存截断
        long windowFrom = Math.max(from, to - retentionMillis);
        // 与采集侧的同锁发布配对：状态与留存要么整轮旧、要么整轮新；统计在锁内完成，判定与落盘在锁外
        return collector.read((latest, store) -> {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("collectedAt", latest.collectedAt);
            body.put("durationMillis", latest.durationMillis);
            body.put("failedProviders", latest.failedProviders);
            body.put("providers", MetricTextRegistry.providerTitles(lang));
            body.put("intervalMillis", intervalMillis);
            body.put("retentionMillis", retentionMillis);
            body.put("from", windowFrom);
            body.put("to", to);
            body.put("items", summarize(store, windowFrom, to, lang, withText, intervalMillis));
            return body;
        });
    }

    /**
     * 全部保留记录的头部（最新在前）、当前设置、留存口径与最近一条的 id
     */
    public Map<String, Object> listRecords() throws Exception {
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

    /**
     * 某次巡检的完整正文，标题按语言解析；记录不存在时返回 null
     */
    public Map<String, Object> recordDetail(String id, String lang) throws Exception {
        synchronized (lock) {
            Map<String, Object> head = find(id);
            if (head == null) return null;
            String text = store().get(BODY_PREFIX + id);
            if (text == null) return null;
            return reportBody(head, readList(decode(text)), lang);
        }
    }

    /**
     * 删除一条记录（正文与索引一起删）；记录不存在时返回 false
     */
    /**
     * 删除一条记录；记录不存在时返回 false
     */
    boolean delete(String id) throws Exception {
        return delete(Collections.singletonList(id)) > 0;
    }

    /**
     * 批量删除记录，返回实际删掉的条数（不存在的编号不计）。
     * 删完一条记录都不剩时记下时刻：定时巡检从这个时刻起等满一个周期，不会因为「没有记录」马上补一条。
     */
    int delete(Collection<String> ids) throws Exception {
        Set<String> targets = new HashSet<>(ids);
        synchronized (lock) {
            List<Map<String, Object>> index = index();
            int removed = 0;
            for (int i = index.size() - 1; i >= 0; i--) {
                if (targets.remove(String.valueOf(index.get(i).get("id")))) {
                    index.remove(i);
                    removed++;
                }
            }
            if (removed == 0) return 0;
            store().put(KEY_INDEX, json.toJson(index));
            for (String id : ids) {
                store().delete(BODY_PREFIX + id);
            }
            if (index.isEmpty()) clearedAt = System.currentTimeMillis();
            return removed;
        }
    }

    /**
     * 上次巡检时间（索引第一条的 at）；没有记录时取记录被全部删除的时刻，
     * 调度据此判断是否到点：刚清空的历史要等满一个周期，不会立刻补一条
     */
    long lastRecordAt() {
        try {
            synchronized (lock) {
                List<Map<String, Object>> index = index();
                return index.isEmpty() ? clearedAt : number(index.get(0).get("at"));
            }
        } catch (Exception e) {
            logger.warn("读取巡检历史索引失败: " + e);
            return 0;
        }
    }

    // ------------------------------------------------------------------ 内部

    private Map<String, Object> recordHead(String trigger, long from, long to, long intervalMillis,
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

    /**
     * 详情响应与实时接口同构（前端复用同一套报告构建），另带 record 头部
     */
    private Map<String, Object> reportBody(Map<String, Object> head, List<Map<String, Object>> items, String lang) {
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

    /**
     * 索引里没有的正文一并删除（写正文成功但更新索引失败时留下的残留）
     */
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
    public static List<Map<String, Object>> itemsOf(Object value) {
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
