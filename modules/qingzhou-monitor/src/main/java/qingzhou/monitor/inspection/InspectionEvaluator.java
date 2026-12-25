package qingzhou.monitor.inspection;

import java.util.*;

/**
 * 系统巡检的通用风险判定（v3）。
 * <p>
 * 归族只看四样东西：指标类型、指标名词（按 {@code _} 拆词）、语义标签（reason / kind / result / stage / type）的取值、
 * 同一来源内可配对的上限序列；阈值按族统一，不逐指标写死，也不读指标登记表——指标随部署的应用动态变化，
 * 新增指标不需要改规则，只有出现新的语义词时才扩词表。
 * <p>
 * 纯函数：只读传入的统计与分桶，不读任何外部状态，便于单测。判定结果写回每项的
 * level（normal / warn / critical）、rule（规则编号）、evidence（依据数值，键序即文案参数顺序）与 stale。
 * <p>
 * 阈值出处见设计文档 11.3：Prometheus 命名约定与告警实践、USE 方法、四黄金信号、node exporter mixin、
 * JVM 规则集、Atlassian 应用指标、GC 开销惯例；趋势显著性用 Mann–Kendall，斜率用 Theil–Sen。
 */
final class InspectionEvaluator {
    /**
     * 规则版本号：规则或词表调整后递增，历史记录仍显示当时的判定
     */
    static final String RULES_VERSION = "4";

    private static final String NORMAL = "normal";
    private static final String WARN = "warn";
    private static final String CRITICAL = "critical";

    private static final int BUCKETS = InspectionService.BUCKETS;
    // 趋势判定至少要 8 个有效桶（12 桶中允许缺 4 个）
    private static final int MIN_TREND_BUCKETS = 8;
    // Mann–Kendall 正态近似：z ≥ 1.96 约 p < 0.05，z ≥ 2.58 约 p < 0.01
    private static final double Z_SIGNIFICANT = 1.96;
    private static final double Z_STRONG = 2.58;
    // 持续性：最近连续 3 个趋势桶（默认 15 分钟）
    private static final int SUSTAIN_BUCKETS = 3;
    // 持续积压：最近 1 小时 12 桶中至少 9 桶 > 0
    private static final int BACKLOG_BUCKETS = 9;

    // 名称解析：累计型先剥 _total 再剥单位词，瞬时型只剥单位词（gauge 的 total 是上限词，不能剥）
    private static final Set<String> UNIT_WORDS = words("bytes", "seconds", "millis", "percent", "ratio");
    private static final Set<String> USAGE_WORDS = words("used", "open");
    private static final Set<String> LIMIT_WORDS = words("max", "total", "limit", "capacity");
    private static final Set<String> BACKLOG_WORDS = words("queue", "waiters", "pending", "backlog", "reserved");
    private static final Set<String> SIZE_WORDS = words("registered", "routes", "packages", "entries", "instances",
            "apps", "targets", "cached", "users", "files", "conversations", "archived");
    private static final Set<String> LOAD_WINDOWS = words("1m", "5m", "15m");
    private static final Set<String> SEMANTIC_LABELS = words("reason", "kind", "result", "stage", "type");

    // 错误词表四档 + 正常词（名称词或语义标签取值，忽略大小写）；枚举顺序即严重程度
    private enum Tier {SECURITY, FAULT, SELF_HEAL, NOISE, NORMAL}

    private static final Map<String, Tier> TIERS = tiers();

    // E1：异常线看最近 5 分钟增量，关注线看已停止时的整窗新增
    private static final int SECURITY_CRITICAL = 10;
    private static final int FAULT_CRITICAL = 5;
    private static final int STOPPED_WARN = 1;
    private static final int SELF_HEAL_WARN = 10;
    private static final int NOISE_WARN = 50;

    // 容量占比（node exporter mixin：文件描述符 > 70% / > 90%；Atlassian：堆 > 90%）
    private static final double CAPACITY_WARN = 0.80;
    private static final double CAPACITY_CRITICAL = 0.90;
    // 占比族持续上升：每小时升幅 ≥ 满量程 1.5%
    private static final double RISE_FULL_SCALE = 0.015;
    // 预测前置：当前占比至少 20%；异常档预测时长固定 4 小时
    private static final double PREDICT_MIN_CURRENT = 0.20;
    private static final double PREDICT_HOURS_CRITICAL = 4;

    // 利用率（node exporter mixin：CPU > 90% 持续 15 分钟；Atlassian：CPU > 80%）
    private static final double PERCENT_WARN = 80;
    private static final double PERCENT_CRITICAL = 95;
    private static final double PROCESS_CPU_WARN = 80;
    private static final double LOAD_WARN = 0.7;
    private static final double LOAD_CRITICAL = 1.0;

    // 积压下限：非字节 10、字节 1 MB
    private static final double BACKLOG_FLOOR = 10;
    private static final double BACKLOG_FLOOR_BYTES = 1024 * 1024;
    // 数据年龄：末值 > 120 秒
    private static final double AGE_LIMIT_SECONDS = 120;
    // 单位下限（G1 与 C4 相对口径）：_bytes 256 MB、_percent 20 个点、其它 100
    private static final double FLOOR_BYTES = 256L * 1024 * 1024;
    private static final double FLOOR_PERCENT = 20;
    private static final double FLOOR_OTHER = 100;

    // GC：耗时占比 > 5% 关注 / > 10% 异常；老年代或整堆回收最近 15 分钟 ≥ 15 次
    private static final double GC_RATIO_WARN = 0.05;
    private static final double GC_RATIO_CRITICAL = 0.10;
    private static final double OLD_GC_LIMIT = 15;
    // 类加载速率 > 100 个/秒；线程数每小时升幅 ≥ 8% 且 ≥ 100，> 300 关注
    private static final double CLASS_LOAD_RATE_LIMIT = 100;
    private static final double THREAD_GROWTH_PERCENT = 8;
    private static final double THREAD_FLOOR = 100;
    private static final double THREAD_LIMIT = 300;

    // 增速突增：最近 15 分钟增量 ≥ 之前 45 分钟每 15 分钟均值的 3 倍，且 ≥ 20
    private static final double SPIKE_RATIO = 3;
    private static final double SPIKE_FLOOR = 20;

    // 采样不足：低于期望点数（观测期时长 ÷ 采集间隔）的 50%
    private static final double SAMPLE_RATIO = 0.5;
    // 停止上报：至少 3 个采集间隔，且不少于 2 分钟
    private static final long STALE_FLOOR_MILLIS = 2 * 60_000L;

    private InspectionEvaluator() {
    }

    /**
     * 判定上下文：数据窗口与采集口径。窗口时长决定趋势与预测的时长上限（预测时长 ≤ 4 × 窗口）。
     */
    static final class Context {
        final long from;
        final long to;
        final long intervalMillis;
        final long collectedAt;

        Context(long from, long to, long intervalMillis, long collectedAt) {
            this.from = from;
            this.to = to;
            this.intervalMillis = Math.max(1, intervalMillis);
            this.collectedAt = collectedAt;
        }

        long windowMillis() {
            return Math.max(1, to - from);
        }

        double windowHours() {
            return windowMillis() / 3_600_000.0;
        }

        /**
         * 窗口桶宽（毫秒）
         */
        long windowBucketMillis() {
            return Math.max(1, windowMillis() / BUCKETS);
        }

        /**
         * 趋势桶宽（毫秒）：与 InspectionService.trendBucketMillis 同口径
         */
        long trendBucketMillis() {
            return InspectionService.trendBucketMillis(intervalMillis);
        }

        long staleLimitMillis() {
            return Math.max(intervalMillis * 3, STALE_FLOOR_MILLIS);
        }
    }

    /**
     * 对全部序列做判定，结果写回每项。同一指标命中多条规则时取最严重的一条，依据只保留这一条。
     */
    static void evaluate(List<Map<String, Object>> items, Context context) {
        List<Series> all = new ArrayList<>(items.size());
        for (Map<String, Object> raw : items) {
            all.add(new Series(raw, context));
        }
        SeriesIndex index = new SeriesIndex(all);
        for (Series series : all) {
            List<Hit> hits = new ArrayList<>(4);
            dataQuality(series, hits, context, index);
            if (series.counter) {
                counterRules(series, hits, context, index);
            } else {
                gaugeRules(series, hits, context, index);
            }
            Hit best = pick(hits);
            series.raw.put("level", best == null ? NORMAL : best.level);
            series.raw.put("rule", best == null ? null : best.rule);
            if (best != null) {
                series.raw.put("evidence", best.evidence);
            }
            series.raw.put("stale", series.stale);
        }
    }

    // ------------------------------------------------------------------ 数据质量（Q1–Q5）

    private static void dataQuality(Series series, List<Hit> hits, Context context, SeriesIndex index) {
        if (!Double.isFinite(series.min) || !Double.isFinite(series.max) || !Double.isFinite(series.last)
                || !Double.isFinite(series.avg)) {
            hits.add(hit("Q4", CRITICAL, "kind", "nonFinite"));
        } else {
            if (series.min < 0 && !"monitor_value".equals(series.metricName)) {
                hits.add(hit("Q4", CRITICAL, "kind", "negative", "value", series.min));
            }
            if (series.percent && !series.processPrefix && series.max > 100) {
                hits.add(hit("Q4", CRITICAL, "kind", "percent", "value", series.max));
            }
        }
        // 停止上报：本机序列判关注；远程序列只标 stale，离线情况由页面按实例列表展示
        if (series.stale && series.instance.isEmpty()) {
            hits.add(hit("Q1", WARN, "lastAt", series.lastAt, "limitMillis", context.staleLimitMillis()));
        }
        // 采样不足：期望点数按观测期（首末采样之间）算，不按整窗——平台刚启动、指标刚出现时序列本来就短，
        // 那不是数据质量风险；只有观测期内丢点（采集失败、来源间歇不可用）才算
        double expected = Math.max(0, series.lastAt - series.firstAt) / (double) context.intervalMillis;
        if (series.count < expected * SAMPLE_RATIO) {
            hits.add(hit("Q3", WARN, "count", series.count, "expected", Math.round(expected)));
        }
        if (series.counter && series.resets > 0) {
            hits.add(hit("Q5", WARN, "resets", series.resets, "restart", index.instance(series).uptimeDecreased));
        }
    }

    // ------------------------------------------------------------------ 累计型

    private static void counterRules(Series series, List<Hit> hits, Context context, SeriesIndex index) {
        if (series.has("gc")) {
            if (series.has("time")) {
                gcTimeRatio(series, hits, index);
            } else {
                oldGcFrequency(series, hits);
            }
            return;
        }
        if (series.has("classes")) {
            classLoadRate(series, hits, context, index);
            return;
        }
        Tier tier = tierOf(series);
        if (tier != null && tier != Tier.NORMAL) {
            errorIncrease(series, hits, tier);
        }
        spike(series, hits);
    }

    /**
     * 词表命中：语义标签取值优先（先整值、再按 _ 拆词），其次名称词；多词命中取 安全 > 故障 > 自愈 > 噪声
     */
    private static Tier tierOf(Series series) {
        Tier best = null;
        for (Map.Entry<String, String> entry : series.labels.entrySet()) {
            if (!SEMANTIC_LABELS.contains(entry.getKey())) continue;
            String value = entry.getValue().toLowerCase(Locale.ROOT);
            Tier tier = TIERS.get(value);
            if (tier == null) {
                for (String word : value.split("_")) {
                    tier = TIERS.get(word);
                    if (tier != null) break;
                }
            }
            best = higherTier(best, tier);
        }
        if (best != null) return best;
        for (String word : series.words) {
            best = higherTier(best, TIERS.get(word));
        }
        return best;
    }

    private static Tier higherTier(Tier a, Tier b) {
        if (b == null) return a;
        if (a == null) return b;
        return b.ordinal() < a.ordinal() ? b : a;
    }

    /**
     * E1 错误增量：最近 5 分钟仍在新增到达异常线为异常；仍在新增但未到线、已停止但整窗有新增为关注
     */
    private static void errorIncrease(Series series, List<Hit> hits, Tier tier) {
        double window = series.last - series.first;
        if (!(window >= 0)) return; // 计数被重置：增量不可信（Q5 已标）
        double recent = Double.isNaN(series.recent) ? 0 : series.recent;
        if (recent < 0) return;
        Object[] evidence = {"tier", tier.name().toLowerCase(Locale.ROOT), "recent", recent, "window", window};
        switch (tier) {
            case SECURITY:
            case FAULT: {
                int critical = tier == Tier.SECURITY ? SECURITY_CRITICAL : FAULT_CRITICAL;
                if (recent >= critical) {
                    hits.add(hit("E1", CRITICAL, evidence));
                } else if (recent > 0 || window >= STOPPED_WARN) {
                    hits.add(hit("E1", WARN, evidence));
                }
                break;
            }
            case SELF_HEAL:
                if (recent >= SELF_HEAL_WARN || window >= SELF_HEAL_WARN) {
                    hits.add(hit("E1", WARN, evidence));
                }
                break;
            case NOISE:
                if (window >= NOISE_WARN) {
                    hits.add(hit("E1", WARN, evidence));
                }
                break;
            default:
                break;
        }
    }

    /**
     * E2 增速突增（任意累计型）：最近 15 分钟增量 ≥ 之前 45 分钟每 15 分钟均值的 3 倍，且 ≥ 20
     */
    private static void spike(Series series, List<Hit> hits) {
        Double recent15 = tailSum(series.trend, SUSTAIN_BUCKETS);
        if (recent15 == null || recent15 < SPIKE_FLOOR) return;
        double sum = 0;
        int valid = 0;
        for (int i = 0; i < BUCKETS - SUSTAIN_BUCKETS; i++) {
            if (series.trend[i] != null) {
                sum += series.trend[i];
                valid++;
            }
        }
        if (valid < 6) return; // 之前 45 分钟缺采样太多，基准不可信
        double base15 = sum * SUSTAIN_BUCKETS / valid;
        if (recent15 >= SPIKE_RATIO * base15) {
            hits.add(hit("E2", WARN, "recent15", recent15, "base15", base15));
        }
    }

    /**
     * J1 GC 耗时占比：Σ GC 耗时整窗增量 ÷ 运行时长整窗增量；结论挂在增量最大的那条 GC 耗时序列上
     */
    private static void gcTimeRatio(Series series, List<Hit> hits, SeriesIndex index) {
        Instance instance = index.instance(series);
        if (instance.gcTimeTop != series || !instance.gcTimeTrustworthy) return;
        double uptime = instance.uptimeIncrease;
        if (!(uptime > 0)) return;
        double ratio = instance.gcTimeIncrease / uptime;
        if (ratio > GC_RATIO_CRITICAL) {
            hits.add(hit("J1", CRITICAL, "ratio", ratio, "gcSeconds", instance.gcTimeIncrease, "uptimeSeconds", uptime));
        } else if (ratio > GC_RATIO_WARN) {
            hits.add(hit("J1", WARN, "ratio", ratio, "gcSeconds", instance.gcTimeIncrease, "uptimeSeconds", uptime));
        }
    }

    /**
     * J2 老年代或整堆回收频率：gc 标签值含 old / full / major / mark sweep，最近 15 分钟 ≥ 15 次
     */
    private static void oldGcFrequency(Series series, List<Hit> hits) {
        String gc = series.labels.get("gc");
        if (gc == null) return;
        String value = gc.toLowerCase(Locale.ROOT);
        if (!value.contains("old") && !value.contains("full") && !value.contains("major")
                && !value.contains("mark sweep")) {
            return;
        }
        Double recent15 = tailSum(series.trend, SUSTAIN_BUCKETS);
        if (recent15 == null || recent15 < OLD_GC_LIMIT) return;
        hits.add(hit("J2", WARN, "count", recent15, "limit", OLD_GC_LIMIT, "gc", gc));
    }

    /**
     * J5 类加载速率异常：最近 15 分钟 > 100 个/秒 且整窗显著
     */
    private static void classLoadRate(Series series, List<Hit> hits, Context context, SeriesIndex index) {
        if (!trendAllowed(series, context, index)) return;
        Double recent15 = tailSum(series.trend, SUSTAIN_BUCKETS);
        if (recent15 == null) return;
        double rate = recent15 / (SUSTAIN_BUCKETS * context.trendBucketMillis() / 1000.0);
        if (rate <= CLASS_LOAD_RATE_LIMIT) return;
        if (mannKendall(series.window) < Z_SIGNIFICANT) return;
        hits.add(hit("J5", WARN, "rate", rate, "limit", CLASS_LOAD_RATE_LIMIT));
    }

    // ------------------------------------------------------------------ 瞬时型

    private static void gaugeRules(Series series, List<Hit> hits, Context context, SeriesIndex index) {
        if (series.has("stale")) {
            if (series.last > 0) hits.add(hit("T1", CRITICAL, "kind", "stale", "last", series.last));
            return;
        }
        if (series.has("locked")) {
            if (series.last > 0) hits.add(hit("T1", WARN, "kind", "locked", "last", series.last));
            return;
        }
        if ("failures".equals(series.lastWord)) {
            if (series.last >= 3) {
                hits.add(hit("T1", CRITICAL, "kind", "failures", "last", series.last, "limit", 3));
            } else if (series.last >= 1) {
                hits.add(hit("T1", WARN, "kind", "failures", "last", series.last, "limit", 1));
            }
            return;
        }
        if (series.has("registered")) {
            if (series.max <= 1) { // 布尔型
                if (series.last == 0) {
                    hits.add(hit("T1", CRITICAL, "kind", "registered", "last", series.last));
                } else if (series.min == 0) {
                    hits.add(hit("T2", WARN, "min", series.min, "last", series.last));
                }
                return;
            }
            sizeTrend(series, hits, context, index); // 计数型按规模词处理
            return;
        }
        if (series.hasAny(BACKLOG_WORDS)) {
            backlog(series, hits, context, index);
            return;
        }
        if (series.has("temp") && "files".equals(series.lastWord)) {
            if (series.last > 0) hits.add(hit("S3", WARN, "last", series.last));
            return;
        }
        if (series.rawHasAny(USAGE_WORDS)) {
            Series limit = index.limits.get(pairKey(series));
            if (limit != null && limit.last > 0) {
                capacity(series, limit, hits, context, index);
            } else {
                relativeRise(series, hits, context, index);
            }
            return;
        }
        if (series.percent) {
            utilization(series, hits, index);
            if (series.processPrefix) processCpu(series, hits);
            return;
        }
        if (series.has("load") && LOAD_WINDOWS.contains(series.lastWord)) {
            load(series, hits, index);
            return;
        }
        if (series.has("age")) {
            dataAge(series, hits);
            return;
        }
        if (series.has("threads") && "live".equals(series.lastWord)) {
            threads(series, hits, context, index);
            return;
        }
        if (series.has("uptime") || series.rawHasAny(LIMIT_WORDS)) {
            return; // 运行时长与上限序列（配对基数）本身不判趋势
        }
        if (SIZE_WORDS.contains(series.lastWord)) {
            sizeTrend(series, hits, context, index);
            return;
        }
        generalTrend(series, hits, context, index);
    }

    /**
     * C1–C4 容量占比：用量序列与同来源同标签的上限序列配对
     */
    private static void capacity(Series series, Series limit, List<Hit> hits, Context context, SeriesIndex index) {
        double current = series.last / limit.last;
        Double[] ratioTrend = ratio(series.trend, limit.trend);
        Double[] ratioWindow = ratio(series.window, limit.window);

        // C1 容量占比持续达线：最近连续 3 个 5 分钟桶的占比均值
        Double tail = tailMean(ratioTrend, SUSTAIN_BUCKETS);
        boolean critical = false;
        if (tail != null) {
            if (tail >= CAPACITY_CRITICAL) {
                critical = true;
                hits.add(hit("C1", CRITICAL, "ratio", tail, "limit", CAPACITY_CRITICAL));
            } else if (tail >= CAPACITY_WARN) {
                hits.add(hit("C1", WARN, "ratio", tail, "limit", CAPACITY_WARN));
            }
        }

        // C2 峰值曾达异常线：单点尖峰兜底，只给关注
        double peak = peak(ratioWindow, series, limit);
        if (!critical && peak >= CAPACITY_CRITICAL) {
            hits.add(hit("C2", WARN, "peak", peak, "limit", CAPACITY_CRITICAL));
        }

        boolean trend = trendAllowed(series, context, index);
        if (current >= PREDICT_MIN_CURRENT && trend && validCount(ratioWindow) >= MIN_TREND_BUCKETS) {
            // C3 预测耗尽：预测目标是异常线而不是 100%
            double slope = perHour(theilSen(ratioWindow), context.windowBucketMillis());
            if (slope > 0) {
                double hours = (CAPACITY_CRITICAL - current) / slope;
                double zWindow = mannKendall(ratioWindow);
                if (zWindow >= Z_STRONG && current >= CAPACITY_WARN && mannKendall(ratioTrend) >= Z_SIGNIFICANT
                        && hours <= PREDICT_HOURS_CRITICAL) {
                    hits.add(hit("C3", CRITICAL, "current", current, "slope", slope, "z", zWindow, "hours", hours));
                } else if (zWindow >= Z_SIGNIFICANT && hours <= 4 * context.windowHours()) {
                    hits.add(hit("C3", WARN, "current", current, "slope", slope, "z", zWindow, "hours", hours));
                }
            }
        }

        // C4 占比族持续上升：未达关注线时看整窗斜率
        if ((tail == null || tail < CAPACITY_WARN) && trend && validCount(series.window) >= MIN_TREND_BUCKETS
                && mannKendall(series.window) >= Z_SIGNIFICANT) {
            double usageSlope = perHour(theilSen(series.window), context.windowBucketMillis());
            if (usageSlope >= RISE_FULL_SCALE * limit.last) {
                hits.add(hit("C4", WARN, "slope", usageSlope, "full", limit.last, "limit", RISE_FULL_SCALE));
            }
        }
    }

    /**
     * 整窗最大占比：优先按桶比值（同一时刻的用量 ÷ 上限），桶缺失时退化为整窗最大值之比
     */
    private static double peak(Double[] ratioWindow, Series series, Series limit) {
        double peak = 0;
        for (Double value : ratioWindow) {
            if (value != null && value > peak) peak = value;
        }
        if (peak > 0) return peak;
        return limit.max > 0 ? series.max / limit.max : 0;
    }

    /**
     * C4 相对口径：有用量词但没有配对上限（连接数、在用量等）
     */
    private static void relativeRise(Series series, List<Hit> hits, Context context, SeriesIndex index) {
        if (!windowTrend(series, context, index)) return;
        double floor = unitFloor(series);
        if (series.last >= series.first * 1.5 && series.last - series.first >= floor) {
            hits.add(hit("C4", WARN, "first", series.first, "last", series.last, "floor", floor));
        }
    }

    /**
     * U1 利用率持续达线：连续 3 桶均值；进程级先 ÷ 核数
     */
    private static void utilization(Series series, List<Hit> hits, SeriesIndex index) {
        double divisor = series.processPrefix ? index.instance(series).cpuCount : 1;
        Double tail = tailMean(scale(series.trend, divisor), SUSTAIN_BUCKETS);
        double value = tail != null ? tail : series.last / divisor;
        if (value >= PERCENT_CRITICAL) {
            hits.add(hit("U1", CRITICAL, "value", value, "limit", PERCENT_CRITICAL));
        } else if (value >= PERCENT_WARN) {
            hits.add(hit("U1", WARN, "value", value, "limit", PERCENT_WARN));
        }
    }

    /**
     * U2 进程 CPU 单核打满：原始值（单核 = 100%）≥ 80% 持续 15 分钟
     */
    private static void processCpu(Series series, List<Hit> hits) {
        Double tail = tailMean(series.trend, SUSTAIN_BUCKETS);
        if (tail != null && tail >= PROCESS_CPU_WARN) {
            hits.add(hit("U2", WARN, "value", tail, "limit", PROCESS_CPU_WARN));
        }
    }

    /**
     * U1 负载：÷ 核数后 0.7 关注 / 1.0 异常
     */
    private static void load(Series series, List<Hit> hits, SeriesIndex index) {
        double cpuCount = index.instance(series).cpuCount;
        Double tail = tailMean(scale(series.trend, cpuCount), SUSTAIN_BUCKETS);
        double value = tail != null ? tail : series.last / cpuCount;
        if (value >= LOAD_CRITICAL) {
            hits.add(hit("U1", CRITICAL, "perCore", value, "limit", LOAD_CRITICAL));
        } else if (value >= LOAD_WARN) {
            hits.add(hit("U1", WARN, "perCore", value, "limit", LOAD_WARN));
        }
    }

    /**
     * S1 持续积压、S2 积压扩大
     */
    private static void backlog(Series series, List<Hit> hits, Context context, SeriesIndex index) {
        double floor = series.bytes ? BACKLOG_FLOOR_BYTES : BACKLOG_FLOOR;
        int over = 0;
        for (Double value : series.trend) {
            if (value != null && value > 0) over++;
        }
        if (over >= BACKLOG_BUCKETS && series.last >= floor) {
            hits.add(hit("S1", WARN, "buckets", over, "last", series.last, "floor", floor));
        }
        if (!trendAllowed(series, context, index)) return;
        if (mannKendall(series.trend) < Z_SIGNIFICANT) return;
        double first = firstValid(series.trend);
        double last = lastValid(series.trend);
        if (Double.isNaN(first) || Double.isNaN(last)) return;
        if (last >= first * 2 && series.last >= floor) {
            hits.add(hit("S2", WARN, "first", first, "last", last, "floor", floor));
        }
    }

    /**
     * F1 数据超龄、F2 采集停滞（年龄持续变大）
     */
    private static void dataAge(Series series, List<Hit> hits) {
        if (!(series.last > AGE_LIMIT_SECONDS)) return;
        hits.add(hit("F1", WARN, "last", series.last, "limit", AGE_LIMIT_SECONDS));
        double z = mannKendall(series.trend);
        if (z >= Z_SIGNIFICANT && theilSen(series.trend) > 0) {
            hits.add(hit("F2", CRITICAL, "last", series.last, "limit", AGE_LIMIT_SECONDS, "z", z));
        }
    }

    /**
     * J3 线程数：持续增长，或末值超过 300
     */
    private static void threads(Series series, List<Hit> hits, Context context, SeriesIndex index) {
        if (series.last > THREAD_LIMIT) {
            hits.add(hit("J3", WARN, "last", series.last, "limit", THREAD_LIMIT));
        }
        if (!windowTrend(series, context, index)) return;
        double base = series.first > 0 ? series.first : series.last;
        if (!(base > 0)) return;
        double percentPerHour = perHour(theilSen(series.window), context.windowBucketMillis()) / base * 100;
        if (percentPerHour >= THREAD_GROWTH_PERCENT && series.last >= THREAD_FLOOR) {
            hits.add(hit("J3", WARN, "last", series.last, "percentPerHour", percentPerHour, "limit",
                    THREAD_GROWTH_PERCENT));
        }
    }

    /**
     * G1 规模族只判下降：跌零（末值 0 且整窗最大 > 0）直接关注，腰斩需整窗显著
     */
    private static void sizeTrend(Series series, List<Hit> hits, Context context, SeriesIndex index) {
        if (series.last == 0 && series.max > 0) {
            hits.add(hit("G1", WARN, "dir", "zero", "max", series.max, "last", series.last));
            return;
        }
        if (!windowTrend(series, context, index)) return;
        double floor = unitFloor(series);
        if (series.last <= series.max * 0.5 && series.max - series.last >= floor) {
            hits.add(hit("G1", WARN, "dir", "down", "max", series.max, "last", series.last, "floor", floor));
        }
    }

    /**
     * G1 通用趋势兜底：整窗显著 + 幅度门槛；只给关注，不给异常
     */
    private static void generalTrend(Series series, List<Hit> hits, Context context, SeriesIndex index) {
        if (!windowTrend(series, context, index)) return;
        double floor = unitFloor(series);
        if (series.last >= series.first * 1.5 && series.last - series.first >= floor) {
            hits.add(hit("G1", WARN, "dir", "up", "first", series.first, "last", series.last, "floor", floor));
        } else if (series.last <= series.max * 0.5 && series.max - series.last >= floor) {
            hits.add(hit("G1", WARN, "dir", "down", "first", series.first, "last", series.last, "max", series.max,
                    "floor", floor));
        }
    }

    // ------------------------------------------------------------------ 统计

    /**
     * 趋势前置：运行时长不足一个数据窗口时不判趋势（堆、线程、类加载都在自然爬升）。
     * 没有运行时长指标时不做限制。
     */
    private static boolean trendAllowed(Series series, Context context, SeriesIndex index) {
        double uptime = index.instance(series).uptimeSeconds;
        if (Double.isNaN(uptime)) return true;
        return uptime * 1000 >= context.windowMillis();
    }

    /**
     * 整窗趋势可判：运行时长足够、有效桶达标且 Mann–Kendall 显著。规模/通用趋势/线程/相对上升共用此前置。
     */
    private static boolean windowTrend(Series series, Context context, SeriesIndex index) {
        return trendAllowed(series, context, index)
                && validCount(series.window) >= MIN_TREND_BUCKETS
                && mannKendall(series.window) >= Z_SIGNIFICANT;
    }

    private static int validCount(Double[] buckets) {
        int count = 0;
        for (Double value : buckets) {
            if (value != null) count++;
        }
        return count;
    }

    /**
     * Theil–Sen 斜率（每桶）：成对斜率的中位数，崩溃点约 29%，抗离群点
     */
    private static double theilSen(Double[] buckets) {
        List<Double> slopes = new ArrayList<>();
        for (int i = 0; i < buckets.length; i++) {
            if (buckets[i] == null) continue;
            for (int j = i + 1; j < buckets.length; j++) {
                if (buckets[j] == null) continue;
                slopes.add((buckets[j] - buckets[i]) / (double) (j - i));
            }
        }
        if (slopes.isEmpty()) return 0;
        Collections.sort(slopes);
        int middle = slopes.size() / 2;
        return slopes.size() % 2 == 1 ? slopes.get(middle) : (slopes.get(middle - 1) + slopes.get(middle)) / 2;
    }

    /**
     * Mann–Kendall 检验的 z 值绝对值（正态近似，含结修正与连续性修正）；方向由斜率另行判定
     */
    private static double mannKendall(Double[] buckets) {
        List<Double> values = new ArrayList<>();
        for (Double value : buckets) {
            if (value != null) values.add(value);
        }
        int n = values.size();
        if (n < 4) return 0;
        long s = 0;
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                double delta = values.get(j) - values.get(i);
                if (delta > 0) s++;
                else if (delta < 0) s--;
            }
        }
        // 结修正：相同值的组内不产生比较，但会抬高方差
        Map<Double, Integer> ties = new HashMap<>();
        for (Double value : values) {
            Integer count = ties.get(value);
            ties.put(value, count == null ? 1 : count + 1);
        }
        double variance = n * (n - 1) * (2.0 * n + 5);
        for (int tie : ties.values()) {
            if (tie > 1) variance -= tie * (tie - 1.0) * (2.0 * tie + 5);
        }
        variance /= 18.0;
        if (!(variance > 0)) return 0;
        return Math.abs((s - Math.signum(s)) / Math.sqrt(variance));
    }

    /**
     * 桶斜率换算成每小时变化量
     */
    private static double perHour(double slopePerBucket, long bucketMillis) {
        return slopePerBucket * 3_600_000.0 / bucketMillis;
    }

    /**
     * 最近 n 个桶的均值；任一桶缺采样时返回 null
     */
    private static Double tailMean(Double[] buckets, int n) {
        Double sum = tailSum(buckets, n);
        return sum == null ? null : sum / n;
    }

    /**
     * 最近 n 个桶的和；任一桶缺采样时返回 null
     */
    private static Double tailSum(Double[] buckets, int n) {
        double sum = 0;
        for (int i = buckets.length - n; i < buckets.length; i++) {
            if (i < 0 || buckets[i] == null) return null;
            sum += buckets[i];
        }
        return sum;
    }

    private static Double[] ratio(Double[] usage, Double[] limit) {
        Double[] out = new Double[BUCKETS];
        for (int i = 0; i < BUCKETS; i++) {
            Double u = usage[i];
            Double l = limit[i];
            out[i] = (u == null || l == null || !(l > 0)) ? null : u / l;
        }
        return out;
    }

    private static Double[] scale(Double[] buckets, double divisor) {
        if (divisor == 1) return buckets;
        Double[] out = new Double[BUCKETS];
        for (int i = 0; i < BUCKETS; i++) {
            out[i] = buckets[i] == null ? null : buckets[i] / divisor;
        }
        return out;
    }

    private static double firstValid(Double[] buckets) {
        for (Double value : buckets) {
            if (value != null) return value;
        }
        return Double.NaN;
    }

    private static double lastValid(Double[] buckets) {
        for (int i = buckets.length - 1; i >= 0; i--) {
            if (buckets[i] != null) return buckets[i];
        }
        return Double.NaN;
    }

    private static double unitFloor(Series series) {
        if (series.bytes) return FLOOR_BYTES;
        if (series.percent) return FLOOR_PERCENT;
        return FLOOR_OTHER;
    }

    /**
     * 毫秒指标换算成秒，保证 GC 耗时与运行时长同单位
     */
    private static double seconds(Series series, double value) {
        return series.metricName.endsWith("_millis") ? value / 1000.0 : value;
    }

    /**
     * 配对键：去掉单位词、用量词、上限词后的基名 + 来源 + 标签集（标签完全相同才成对）
     */
    private static String pairKey(Series series) {
        StringBuilder key = new StringBuilder(series.providerId).append('\u0001');
        for (String word : series.rawWords) {
            if (UNIT_WORDS.contains(word) || USAGE_WORDS.contains(word) || LIMIT_WORDS.contains(word)) continue;
            key.append(word).append('_');
        }
        key.append('\u0001');
        for (Map.Entry<String, String> entry : new TreeMap<>(series.labels).entrySet()) {
            key.append(entry.getKey()).append('=').append(entry.getValue()).append('\u0001');
        }
        return key.toString();
    }

    // ------------------------------------------------------------------ 解析与结构

    /**
     * 一条序列的解析结果：统计量、分桶与名称词
     */
    private static final class Series {
        final Map<String, Object> raw;
        final String metricName;
        final String providerId;
        final Map<String, String> labels;
        final boolean counter;
        final double first;
        final double last;
        final double min;
        final double max;
        final double avg;
        final int count;
        final long firstAt;
        final long lastAt;
        final double recent;
        final int resets;
        final Double[] trend;
        final Double[] window;
        /**
         * 名称词：累计型剥掉 _total 后再剥单位词，瞬时型只剥单位词
         */
        final List<String> words;
        /**
         * 原始名称词（未剥离），配对上限序列时用
         */
        final List<String> rawWords;
        final String lastWord;
        final boolean percent;
        final boolean bytes;
        final boolean processPrefix;
        final String instance;
        final boolean stale;

        Series(Map<String, Object> raw, Context context) {
            this.raw = raw;
            this.metricName = string(raw.get("metricName"));
            this.providerId = string(raw.get("providerId"));
            this.counter = "counter".equals(raw.get("type"));
            this.labels = labels(raw.get("labels"));
            this.first = number(raw.get("first"));
            this.last = number(raw.get("last"));
            this.min = number(raw.get("min"));
            this.max = number(raw.get("max"));
            this.avg = number(raw.get("avg"));
            this.count = (int) number(raw.get("count"));
            this.firstAt = (long) number(raw.get("firstAt"));
            this.lastAt = (long) number(raw.get("lastAt"));
            this.recent = raw.containsKey("recent") ? number(raw.get("recent")) : Double.NaN;
            this.resets = (int) number(raw.get("resets"));
            this.trend = buckets(raw.get("trend"));
            this.window = buckets(raw.get("window"));
            this.rawWords = split(metricName);
            this.words = strip(rawWords, counter);
            this.lastWord = words.isEmpty() ? "" : words.get(words.size() - 1);
            this.percent = metricName.endsWith("_percent");
            this.bytes = metricName.endsWith("_bytes");
            this.processPrefix = metricName.startsWith("process_");
            this.instance = labels.containsKey("instance") ? labels.get("instance") : "";
            this.stale = context.collectedAt - lastAt > context.staleLimitMillis();
        }

        boolean has(String word) {
            return words.contains(word);
        }

        boolean hasAny(Collection<String> candidates) {
            for (String word : words) {
                if (candidates.contains(word)) return true;
            }
            return false;
        }

        boolean rawHasAny(Collection<String> candidates) {
            for (String word : rawWords) {
                if (candidates.contains(word)) return true;
            }
            return false;
        }
    }

    /**
     * 判定要用的跨序列索引：配对上限，以及每实例的运行时长 / 核数 / GC 耗时
     */
    private static final class SeriesIndex {
        final Map<String, Series> limits = new HashMap<>();
        final Map<String, Instance> instances = new HashMap<>();

        SeriesIndex(List<Series> all) {
            for (Series series : all) {
                Instance instance = instances.computeIfAbsent(series.instance, key -> new Instance());
                if (series.has("uptime")) {
                    double seconds = seconds(series, series.last);
                    instance.uptimeSeconds = Double.isNaN(instance.uptimeSeconds)
                            ? seconds : Math.max(instance.uptimeSeconds, seconds);
                    instance.uptimeIncrease = seconds(series, series.last - series.first);
                    if (series.last < series.first || series.resets > 0) instance.uptimeDecreased = true;
                }
                if (!series.counter && series.has("cpu") && "count".equals(series.lastWord) && series.last > 0) {
                    instance.cpuCount = series.last;
                }
                if (series.counter && series.has("gc") && series.has("time")) {
                    double increase = seconds(series, series.last - series.first);
                    if (series.resets > 0 || !(increase >= 0)) {
                        instance.gcTimeTrustworthy = false;
                    } else {
                        instance.gcTimeIncrease += increase;
                        if (increase > instance.gcTimeTopIncrease) {
                            instance.gcTimeTop = series;
                            instance.gcTimeTopIncrease = increase;
                        }
                    }
                }
                if (!series.counter && series.rawHasAny(LIMIT_WORDS)) {
                    limits.put(pairKey(series), series);
                }
            }
        }

        Instance instance(Series series) {
            return instances.get(series.instance);
        }
    }

    private static final class Instance {
        double uptimeSeconds = Double.NaN;
        double uptimeIncrease = Double.NaN;
        boolean uptimeDecreased;
        double cpuCount = 1;
        double gcTimeIncrease;
        boolean gcTimeTrustworthy = true;
        Series gcTimeTop;
        double gcTimeTopIncrease = -1;
    }

    private static final class Hit {
        final String rule;
        final String level;
        final Map<String, Object> evidence;

        Hit(String rule, String level, Map<String, Object> evidence) {
            this.rule = rule;
            this.level = level;
            this.evidence = evidence;
        }
    }

    /**
     * 依据按「键, 值」成对传入；键序即前端文案模板的参数顺序
     */
    private static Hit hit(String rule, String level, Object... evidence) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < evidence.length; i += 2) {
            map.put(String.valueOf(evidence[i]), evidence[i + 1]);
        }
        return new Hit(rule, level, map);
    }

    /**
     * 取最严重的一条；同级保留先命中的那条
     */
    private static Hit pick(List<Hit> hits) {
        Hit best = null;
        for (Hit hit : hits) {
            if (best == null || rank(hit.level) > rank(best.level)) best = hit;
        }
        return best;
    }

    private static int rank(String level) {
        return CRITICAL.equals(level) ? 2 : 1;
    }

    private static Set<String> words(String... values) {
        return Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(values)));
    }

    private static Map<String, Tier> tiers() {
        Map<String, Tier> map = new HashMap<>();
        for (String word : words("auth", "authentication", "cross_site", "csrf", "illegal", "forbidden", "denied",
                "decrypt", "unauthorized")) {
            map.put(word, Tier.SECURITY);
        }
        for (String word : words("error", "errors", "failure", "failures", "failed", "rejected", "timeout",
                "timeouts", "expired", "dropped", "interruptions", "fallbacks", "busy", "broken", "lost")) {
            map.put(word, Tier.FAULT);
        }
        for (String word : words("retries", "retry", "reconnects", "reconnect", "reregistrations", "rebuilds",
                "not_ready")) {
            map.put(word, Tier.SELF_HEAL);
        }
        for (String word : words("method", "path", "route", "body", "parameters", "order", "unknown", "not_found",
                "malformed", "format", "unsupported")) {
            map.put(word, Tier.NOISE);
        }
        for (String word : words("ok", "success", "renew", "registered", "new", "cleaned", "released", "archived",
                "deleted", "completed")) {
            map.put(word, Tier.NORMAL);
        }
        return map;
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static double number(Object value) {
        return value instanceof Number ? ((Number) value).doubleValue() : Double.NaN;
    }

    private static Map<String, String> labels(Object value) {
        Map<String, String> labels = new LinkedHashMap<>();
        if (value instanceof Map) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                labels.put(string(entry.getKey()), string(entry.getValue()));
            }
        }
        return labels;
    }

    private static Double[] buckets(Object value) {
        Double[] out = new Double[BUCKETS];
        // 实时与落盘前是 Double[]，读历史正文时是 List，两种都要认
        Object[] array;
        if (value instanceof List) {
            array = ((List<?>) value).toArray();
        } else if (value instanceof Object[]) {
            array = (Object[]) value;
        } else {
            return out;
        }
        for (int i = 0; i < BUCKETS && i < array.length; i++) {
            out[i] = array[i] instanceof Number ? ((Number) array[i]).doubleValue() : null;
        }
        return out;
    }

    private static List<String> split(String name) {
        List<String> words = new ArrayList<>();
        for (String part : name.toLowerCase(Locale.ROOT).split("_")) {
            if (!part.isEmpty()) words.add(part);
        }
        return words;
    }

    private static List<String> strip(List<String> rawWords, boolean counter) {
        List<String> words = new ArrayList<>(rawWords);
        if (counter && !words.isEmpty() && "total".equals(words.get(words.size() - 1))) {
            words.remove(words.size() - 1);
        }
        if (!words.isEmpty() && UNIT_WORDS.contains(words.get(words.size() - 1))) {
            words.remove(words.size() - 1);
        }
        return words;
    }
}
