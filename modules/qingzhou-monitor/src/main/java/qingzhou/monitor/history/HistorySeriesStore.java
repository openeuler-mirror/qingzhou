package qingzhou.monitor.history;

import java.util.*;
import java.util.function.Consumer;

import qingzhou.monitor.MetricTextRegistry;
import qingzhou.monitor.SeriesNaming;
import qingzhou.monitor.api.Metric;

/**
 * 采集结果的内存留存：每个序列一段定长环形缓冲，按保留时长与序列数上限淘汰。
 * 采集线程写入、接口线程读取，两者在实例锁上互斥。
 * 包外消费方经 {@link #forEachSeries} 在锁内共享 {@link Series} 读取；写入与重置仍限包内。
 */
public final class HistorySeriesStore {
    // 序列数上限：达到后移除最久没有更新的序列，给新序列腾出位置，避免内存被撑爆
    private static final int MAX_SERIES = 5000;
    // 单个序列一次返回的最大点数：不足时全量返回，超过时按下标均分抽稀，末点总是保留。
    // 抽稀后相邻点间隔在 1~2 个原始点之间浮动，非严格等距。
    private static final int MAX_POINTS = 300;
    // 缓冲冗余量：写满后仍按保留时长淘汰，边界上的点不会被立刻覆盖
    private static final int EXTRA_CAPACITY = 16;
    // 全部序列的点数预算：单点占 16 字节（long + double），此上限对应约 366MB 的最坏占用。
    // 保留时长与采集间隔由各自配置项定界，组合起来（如 72h/5s）能到 GB 级，须在分配前拦下
    private static final long MAX_TOTAL_POINTS = 24_000_000L;

    // 访问序：appendPoint 的 get 会把序列移到表尾，表头即最久未更新的序列，evictOldest 据此 O(1) 淘汰
    private final Map<String, Series> series = new LinkedHashMap<>(16, 0.75f,
            true // 访问顺序（accessOrder = true）
    );
    // 最近一次 append 的时间点：report 的"当前值"以它为准，调用方无需外传时间戳
    private long lastAppendAt;

    private int capacity;
    private long retentionMillis;

    /**
     * 按采集间隔与保留时长重置缓冲；序列在首次出现时按此容量分配。
     */
    synchronized void reset(long retentionMillis, long intervalMillis) {
        // 容量由保留时长与采集间隔推出，单个配置项各自有界、组合起来没有，超出总点数预算时直接失败（激活即报错）。
        // 全程用 long 算：先截断成 int 再判断，超限值会溢出成小正数（或 0）绕过检查
        long pointsPerSeries = retentionMillis / intervalMillis + EXTRA_CAPACITY;
        long totalPoints = pointsPerSeries * MAX_SERIES;
        if (totalPoints > MAX_TOTAL_POINTS) {
            throw new IllegalArgumentException("history retention too large: " + pointsPerSeries + " points/series x "
                    + MAX_SERIES + " series = " + totalPoints + " points ("
                    + totalPoints * (Long.BYTES + Double.BYTES) / (1024 * 1024) + " MB), limit "
                    + MAX_TOTAL_POINTS + " points");
        }

        series.clear();
        lastAppendAt = 0;

        this.retentionMillis = retentionMillis;
        this.capacity = (int) pointsPerSeries;
    }

    synchronized void clear() {
        series.clear();
        lastAppendAt = 0;
    }

    synchronized void append(long at, Map<String, Set<Metric>> byProvider) {
        // 时间戳取自系统时钟，回拨时它会倒退，破坏 Series 二分依赖的单调前提。
        // 钳到上一轮的时间点：采集与留存都不中断，代价是回拨期间出现相同时间戳的点（非递减仍成立）
        at = Math.max(at, lastAppendAt);
        lastAppendAt = at;
        Set<String> seenKeys = new HashSet<>();
        for (Map.Entry<String, Set<Metric>> entry : byProvider.entrySet()) {
            String providerId = entry.getKey();
            for (Metric metric : entry.getValue()) {
                // 序列口径见 SeriesNaming；标签名合法性在文本渲染边界一次性校验，留存层不重复做
                String key = SeriesNaming.seriesKey(providerId, metric);
                // 同一轮内同一序列重复上报是编程错误：会在同一时间戳写出两个点、值互相覆盖。
                // /metrics 在渲染边界直接抛错，这里同口径抛出，避免两条通道对同一输入给出不同结果
                if (!seenKeys.add(key)) throw new IllegalStateException("duplicate metric series: " + key);
                appendPoint(key, providerId, metric, at);
            }
        }
        // 已消失的序列（应用卸载、远程实例下线）超过保留时长后移除，长期运行不会越积越多
        long expireBefore = at - retentionMillis;
        series.values().removeIf(item -> item.lastAt < expireBefore);
    }

    /**
     * 最近一次 append 时间点的当前值，以及各序列在 [from, to] 内抽稀后的历史。
     * 时间点以本 store 自身为准：与调用方的状态快照同锁读取时不会错轮。
     * withHistory 为 false 时只取当前值，不做窗口截取与抽稀。
     */
    synchronized Report report(long from, long to, String lang, boolean withHistory) {
        Report report = new Report();
        for (Series item : series.values()) {
            if (item.lastAt == lastAppendAt) {
                report.current.add(describe(item, "value", item.valueAt(item.size - 1), lang, true));
            }
            if (!withHistory) continue;
            Map<String, Object> range = range(item, from, to, lang);
            if (range != null) report.history.add(range);
        }
        return report;
    }

    /**
     * 锁内逐条共享序列：与写入在实例锁上互斥，回调期间序列不会被并发改写。
     * 序列引用不得逃逸出回调（锁外读取会看到被覆盖的撕裂数据）；回调只做内存读取与统计，不做耗时 IO。
     * 窗口截取与统计口径由消费方自定，本层不感知。
     */
    public synchronized void forEachSeries(Consumer<Series> consumer) {
        for (Series item : series.values()) {
            consumer.accept(item);
        }
    }

    private void appendPoint(String key, String providerId, Metric metric, long at) {
        Series item = series.get(key); // get 会把序列移到表尾，表头即最久未更新的序列，evictOldest 据此 O(1) 淘汰
        if (item == null) {
            // 容量已满时先腾出最久没有更新的序列；现有序列都还在更新则放弃新序列，避免同一批序列轮流被挤出
            if (series.size() >= MAX_SERIES && !evictOldest(at)) return;
            item = new Series(providerId, metric, capacity);
            series.put(key, item);
        }
        item.add(at, metric.getValue());
    }

    /**
     * 移除最久没有更新的序列（访问序表头）；返回 false 表示所有序列都还在更新，没有可以移除的。
     */
    private boolean evictOldest(long at) {
        Iterator<Series> it = series.values().iterator();
        if (!it.hasNext()) return false;
        Series oldest = it.next();
        if (oldest.lastAt >= at) return false;
        it.remove();
        return true;
    }

    /**
     * 序列在 [from, to] 内的点，抽稀后不超过 MAX_POINTS 个；范围内无点时返回 null。
     */
    private static Map<String, Object> range(Series item, long from, long to, String lang) {
        // 窗口两端由 Series 二分定位；窗口内无点时 first 越过 last
        int first = item.firstIndexAtOrAfter(from);
        int last = item.lastIndexAtOrBefore(to);
        if (first > last) return null;

        // 目标点数：不足上限时全量返回，超过时固定为 MAX_POINTS，末点占用其中最后一格。
        // 不用整数步长，避免点数刚跨过 MAX_POINTS 整数倍时步长跳档、输出骤降（如 301 个点只出 151 个）。
        int pointCount = Math.min(last - first + 1, MAX_POINTS);
        long[] times = new long[pointCount];
        double[] values = new double[pointCount];
        // pointCount 不超过窗口点数，故 step >= 1：round 结果严格递增，且取不到 last（末点单独锚定）。
        // 这是下面 i 不越界的唯一前提——Series.timeAt 越界不报错，会静默读到被覆盖的旧值。
        // pointCount == 1 时循环不执行，step 不会被读取，因此不需要为分母为 0 再写判定。
        double step = (double) (last - first) / (pointCount - 1);
        // 按下标均分取点：times 存的是真实时间戳，横轴按时间渲染，下标间隔不齐不会让曲线失真；
        // 采集丢轮导致时间间隔不均时，按时间均分反而会把输出点浪费在稀疏段，密集段细节丢得更多（实测保真度更差）。
        for (int k = 0; k < pointCount - 1; k++) {
            int i = first + (int) Math.round(k * step);
            times[k] = item.timeAt(i);
            values[k] = item.valueAt(i);
        }
        // 末点必留，保证曲线右端不丢
        times[pointCount - 1] = item.timeAt(last);
        values[pointCount - 1] = item.valueAt(last);
        // 数组已按精确点数填满，无需再拷贝裁剪
        Map<String, Object> entry = describe(item, "times", times, lang, true);
        entry.put("values", values);
        return entry;
    }

    public static Map<String, Object> describe(Series item, String field, Object value, String lang, boolean withText) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", item.name);
        entry.put("type", item.type);
        if (withText) {
            entry.put("title", MetricTextRegistry.findTitle(item.providerId, item.metricName, lang));
            entry.put("help", MetricTextRegistry.findHelp(item.providerId, item.metricName, lang));
        }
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
     * 包外只读：读取须在 forEachSeries 回调（留存锁）内完成，不得改写任何字段。
     */
    public static final class Series {
        final String name;
        public final String providerId;
        public final String metricName;
        public final String type;
        final Map<String, String> labels;
        // 定长环形缓冲：写满后覆盖最旧的点，不产生中间对象
        public final long[] times;
        public final double[] values;

        // 有效点数，也就是逻辑下标的取值范围上界 [0, size)
        int size;
        // 最旧的点所在的物理槽位：写满后每写一个点前移一格，越过末尾回绕到 0
        public int head;
        long lastAt;

        Series(String providerId, Metric metric, int capacity) {
            this.providerId = providerId;
            this.metricName = metric.getName();
            this.name = SeriesNaming.metricName(providerId, metric);
            this.type = metric.getType().name().toLowerCase(Locale.ROOT);
            this.labels = Collections.unmodifiableMap(SeriesNaming.labelsOf(providerId, metric));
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
        public long timeAt(int index) {
            return times[(head + index) % times.length];
        }

        // 与 timeAt 同一映射，保证数值与时间戳一一对应
        public double valueAt(int index) {
            return values[(head + index) % times.length];
        }

        /**
         * 窗口起点的二分：返回第一个时间戳不小于 time 的逻辑下标，即下界（lower bound）。
         * 前提：逻辑下标递增对应时间戳单调不减——append 把时间戳钳到上一轮之后才写入，
         * 时钟回拨时可能出现相同时间戳的点，非递减即可，不需要严格递增。
         * 全部点都早于 time 时返回 size，此时调用方拿到的窗口为空，无需另外的空判分支。
         * 返回 size 而非 size - 1 也是为了让 lastIndexAtOrBefore 的哨兵 -1 与之配对：first > last 即窗口内无点。
         */
        public int firstIndexAtOrAfter(long time) {
            int low = 0;
            int high = size;
            while (low < high) {
                int mid = (low + high) >>> 1;
                // timeAt(mid) 越界会静默读到被覆盖的旧值，故 high 初值取 size、循环内 mid 恒小于 size
                if (timeAt(mid) < time) low = mid + 1;
                else high = mid;
            }
            return low;
        }

        /**
         * 窗口终点的二分：返回最后一个时间戳不大于 time 的逻辑下标，即上界；全部点都晚于 time 时返回 -1。
         * 不写成 firstIndexAtOrAfter(time + 1) - 1：time 来自外部输入，可能已是 Long.MAX_VALUE，加一会溢出成负数。
         */
        public int lastIndexAtOrBefore(long time) {
            int low = 0;
            int high = size;
            while (low < high) {
                int mid = (low + high) >>> 1;
                if (timeAt(mid) <= time) low = mid + 1;
                else high = mid;
            }
            // 循环结束时 low 是第一个时间戳大于 time 的下标，前一位即答案
            return low - 1;
        }
    }
}
