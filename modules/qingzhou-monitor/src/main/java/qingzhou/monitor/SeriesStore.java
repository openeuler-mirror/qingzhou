package qingzhou.monitor;

import java.util.*;

import qingzhou.monitor.api.Metric;

/**
 * 采集结果的内存留存：每个序列一段定长环形缓冲，按保留时长与序列数上限淘汰。
 * 采集线程写入、接口线程读取，两者在实例锁上互斥。
 */
final class SeriesStore {
    // 序列数上限：达到后移除最久没有更新的序列，给新序列腾出位置，避免内存被撑爆
    private static final int MAX_SERIES = 5000;
    // 单个序列一次返回的最大点数：等间隔抽稀，最后一个点总是保留
    private static final int MAX_POINTS = 300;
    // 缓冲冗余量：写满后仍按保留时长淘汰，边界上的点不会被立刻覆盖
    private static final int EXTRA_CAPACITY = 16;

    private final Map<String, Series> series = new LinkedHashMap<>();
    private long retentionMillis;
    private int capacity;
    // 最近一次 append 的时间点：report 的"当前值"以它为准，调用方无需外传时间戳
    private long lastAppendAt;

    /**
     * 按采集间隔与保留时长重置缓冲；序列在首次出现时按此容量分配。
     */
    synchronized void reset(long retentionMillis, long intervalMillis) {
        series.clear();
        lastAppendAt = 0;
        this.retentionMillis = retentionMillis;
        this.capacity = (int) (retentionMillis / intervalMillis) + EXTRA_CAPACITY;
    }

    synchronized void clear() {
        series.clear();
        lastAppendAt = 0;
    }

    synchronized void append(long at, Map<String, Set<Metric>> byProvider) {
        lastAppendAt = at;
        for (Map.Entry<String, Set<Metric>> entry : byProvider.entrySet()) {
            for (Metric metric : entry.getValue()) {
                appendPoint(entry.getKey(), metric, at);
            }
        }
        // 已消失的序列（应用卸载、远程实例下线）超过保留时长后移除，长期运行不会越积越多
        long expireBefore = at - retentionMillis;
        series.values().removeIf(item -> item.lastAt < expireBefore);
    }

    /**
     * 最近一次 append 时间点的当前值，以及各序列在 [from, to] 内抽稀后的历史。
     * 时间点以本 store 自身为准：与调用方的状态快照同锁读取时不会错轮。
     */
    synchronized Report report(long from, long to, String lang) {
        Report report = new Report();
        for (Series item : series.values()) {
            if (item.lastAt == lastAppendAt) {
                report.current.add(describe(item, "value", item.valueAt(item.size - 1), lang));
            }
            Map<String, Object> range = range(item, from, to, lang);
            if (range != null) report.history.add(range);
        }
        return report;
    }

    private void appendPoint(String providerId, Metric metric, long at) {
        String key;
        try {
            key = PrometheusFormat.seriesKey(providerId, metric);
        } catch (IllegalArgumentException e) {
            return; // 非法标签名在文本输出时同样会被拒绝，这里不收录
        }
        Series item = series.get(key);
        if (item == null) {
            // 容量已满时先腾出最久没有更新的序列；现有序列都还在更新则放弃新序列，避免同一批序列轮流被挤出
            if (series.size() >= MAX_SERIES && !evictOldest(at)) return;
            item = new Series(key, providerId, metric, capacity);
            series.put(key, item);
        }
        item.add(at, metric.getValue());
    }

    /**
     * 移除最久没有更新的序列；返回 false 表示所有序列都还在更新，没有可以移除的。
     */
    private boolean evictOldest(long at) {
        Series oldest = null;
        for (Series item : series.values()) {
            if (oldest == null || item.lastAt < oldest.lastAt) oldest = item;
        }
        if (oldest == null || oldest.lastAt >= at) return false;
        series.remove(oldest.key);
        return true;
    }

    /**
     * 序列在 [from, to] 内的点，抽稀后不超过 MAX_POINTS + 1 个；范围内无点时返回 null。
     */
    private static Map<String, Object> range(Series item, long from, long to, String lang) {
        int first = -1;
        int last = -1;
        for (int i = 0; i < item.size; i++) {
            long time = item.timeAt(i);
            if (time < from) continue;
            if (time > to) break;
            if (first < 0) first = i;
            last = i;
        }
        if (first < 0) return null;
        int stride = Math.max(1, (int) Math.ceil((double) (last - first + 1) / MAX_POINTS));
        int size = (last - first + stride - 1) / stride + 1;
        long[] times = new long[size];
        double[] values = new double[size];
        int sampled = 0;
        for (int i = first; i < last; i += stride) {
            times[sampled] = item.timeAt(i);
            values[sampled++] = item.valueAt(i);
        }
        times[sampled] = item.timeAt(last);
        values[sampled++] = item.valueAt(last);
        Map<String, Object> entry = describe(item, "times", Arrays.copyOf(times, sampled), lang);
        entry.put("values", Arrays.copyOf(values, sampled));
        return entry;
    }

    private static Map<String, Object> describe(Series item, String field, Object value, String lang) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", item.name);
        entry.put("type", item.type);
        entry.put("title", MetricTextRegistry.findTitle(item.providerId, item.metricName, lang));
        entry.put("help", MetricTextRegistry.findHelp(item.providerId, item.metricName, lang));
        entry.put("labels", item.labels);
        entry.put(field, value);
        return entry;
    }

    /**
     * 一次读取的结果，须在同一把锁内产出
     */
    static final class Report {
        final List<Map<String, Object>> current = new ArrayList<>();
        final List<Map<String, Object>> history = new ArrayList<>();
    }

    /**
     * 单条序列。times 与 values 按同一逻辑顺序配对：逻辑下标 index 对应的物理槽位为
     * (head + index) % times.length，因此逻辑顺序与物理顺序只在未写满时一致。
     */
    private static final class Series {
        final String key;
        final String name;
        final String providerId;
        final String metricName;
        final String type;
        final Map<String, String> labels;
        // 定长环形缓冲：写满后覆盖最旧的点，不产生中间对象
        final long[] times;
        final double[] values;

        // 有效点数，也就是逻辑下标的取值范围上界 [0, size)
        int size;
        // 最旧的点所在的物理槽位：写满后每写一个点前移一格，越过末尾回绕到 0
        int head;
        long lastAt;

        Series(String key, String providerId, Metric metric, int capacity) {
            this.key = key;
            this.providerId = providerId;
            this.metricName = metric.getName();
            this.name = PrometheusFormat.metricName(providerId, metric);
            this.type = metric.getType().name().toLowerCase(Locale.ROOT);
            this.labels = Collections.unmodifiableMap(PrometheusFormat.labelsOf(providerId, metric));
            this.times = new long[capacity];
            this.values = new double[capacity];
        }

        void add(long time, double value) {
            if (size == times.length) {
                head = (head + 1) % times.length; // 写满：最旧的点被覆盖，读起点前移
            } else {
                size++;
            }
            // 新点写在逻辑末位；写满时它正好是 head 刚腾出的那个槽位
            int tail = (head + size - 1) % times.length;
            times[tail] = time;
            values[tail] = value;
            lastAt = time;
        }

        /**
         * 逻辑下标转物理槽位：从最旧点 head 起向后数 index 格，越过数组末尾按模回绕。
         * 取模用 times.length 而非 size：写满后槽位数恒为数组长度，未写满时 head 为 0 且 index < size <= length。
         * index 须在 [0, size) 内，越界不会报错，会读到被覆盖的旧值或另一个点。
         */
        long timeAt(int index) {
            return times[(head + index) % times.length];
        }

        // 与 timeAt 同一映射，保证数值与时间戳一一对应
        double valueAt(int index) {
            return values[(head + index) % times.length];
        }
    }
}
