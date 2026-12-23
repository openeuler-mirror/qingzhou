package qingzhou.monitor.history;

import qingzhou.monitor.MetricTextRegistry;
import qingzhou.monitor.SeriesNaming;
import qingzhou.monitor.api.Metric;

import java.util.*;

/**
 * 采集结果的内存留存：每个序列一段定长环形缓冲，按保留时长与序列数上限淘汰。
 * 采集线程写入、接口线程读取，两者在实例锁上互斥。
 */
final class HistorySeriesStore {
    // 序列数上限：达到后移除最久没有更新的序列，给新序列腾出位置，避免内存被撑爆
    private static final int MAX_SERIES = 5000;
    // 单个序列一次返回的最大点数：不足时全量返回，超过时按下标均分抽稀，末点总是保留。
    // 抽稀后相邻点间隔在 1~2 个原始点之间浮动，非严格等距。
    private static final int MAX_POINTS = 300;
    // 缓冲冗余量：写满后仍按保留时长淘汰，边界上的点不会被立刻覆盖
    private static final int EXTRA_CAPACITY = 16;
    // 巡检统计里"最近是否仍在增长"的观察窗口：累计型序列的 recent 取末值与该窗口起点值之差
    private static final long RECENT_MILLIS = 5 * 60 * 1000L;
    // 分桶数：趋势（最近 1 小时）与数据窗口各 12 桶，判定器按桶算持续性、斜率与显著性
    static final int BUCKETS = 12;
    // 趋势桶宽：默认 5 分钟；采集间隔超过 2.5 分钟时取 2 × 间隔，保证每桶至少两个采样点
    static final long TREND_BUCKET_MILLIS = 5 * 60 * 1000L;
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
                report.current.add(describe(item, "value", item.valueAt(item.size - 1), lang));
            }
            if (!withHistory) continue;
            Map<String, Object> range = range(item, from, to, lang);
            if (range != null) report.history.add(range);
        }
        return report;
    }

    /**
     * 各序列在 [from, to] 内的统计：点数、首末时间与数值、最小、最大、平均，另加两组分桶。
     * 累计型序列另给 recent（末值减去 RECENT_MILLIS 之前的值，窗口不足该时长时取窗口首值）与 resets（整窗内计数下降次数），状态型不给。
     * 窗口内无点的序列不出现。须与状态快照同锁读取，时间点以本 store 自身为准。
     * withText 为 false 时不带标题与说明（历史记录只存数值与标识，读取时按语言重新解析）。
     */
    synchronized List<Map<String, Object>> summarize(long from, long to, String lang) {
        return summarize(from, to, lang, true, TREND_BUCKET_MILLIS / 2);
    }

    synchronized List<Map<String, Object>> summarize(long from, long to, String lang, boolean withText,
                                                    long intervalMillis) {
        long windowWidth = Math.max(1, (to - from) / BUCKETS);
        // 趋势桶覆盖最近一小时；数据窗口不足一小时时与窗口同范围（周期 1 小时时两组桶完全相同）
        long trendFrom = Math.max(from, to - trendBucketMillis(intervalMillis) * BUCKETS);
        long trendWidth = Math.max(1, (to - trendFrom) / BUCKETS);

        List<Map<String, Object>> items = new ArrayList<>(series.size());
        for (Series item : series.values()) {
            int first = item.firstIndexAtOrAfter(from);
            int last = item.lastIndexAtOrBefore(to);
            if (first > last) continue;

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
            Map<String, Object> entry = describe(item, "first", firstValue, lang, withText);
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
        }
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
        Map<String, Object> entry = describe(item, "times", times, lang);
        entry.put("values", values);
        return entry;
    }

    private static Map<String, Object> describe(Series item, String field, Object value, String lang) {
        return describe(item, field, value, lang, true);
    }

    private static Map<String, Object> describe(Series item, String field, Object value, String lang, boolean withText) {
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
     */
    private static final class Series {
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
        long timeAt(int index) {
            return times[(head + index) % times.length];
        }

        // 与 timeAt 同一映射，保证数值与时间戳一一对应
        double valueAt(int index) {
            return values[(head + index) % times.length];
        }

        /**
         * 窗口起点的二分：返回第一个时间戳不小于 time 的逻辑下标，即下界（lower bound）。
         * 前提：逻辑下标递增对应时间戳单调不减——append 把时间戳钳到上一轮之后才写入，
         * 时钟回拨时可能出现相同时间戳的点，非递减即可，不需要严格递增。
         * 全部点都早于 time 时返回 size，此时调用方拿到的窗口为空，无需另外的空判分支。
         * 返回 size 而非 size - 1 也是为了让 lastIndexAtOrBefore 的哨兵 -1 与之配对：first > last 即窗口内无点。
         */
        int firstIndexAtOrAfter(long time) {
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
        int lastIndexAtOrBefore(long time) {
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
