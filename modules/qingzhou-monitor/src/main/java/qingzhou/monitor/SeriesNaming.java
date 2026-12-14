package qingzhou.monitor;

import qingzhou.monitor.api.Metric;

import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 平台对外指标名与序列口径：历史接口（/history）与文本输出（/metrics）共用，保证两条通道名称一致。
 * 命名规则按 Prometheus 指标名/标签约束制定，但作为平台级对外契约由两条通道共享，独立于具体的文本渲染。
 * 留存层（HistorySeriesStore）与渲染层（PrometheusFormat）都依赖本类，而不互相依赖。
 */
public final class SeriesNaming {
    // 对外指标名：历史接口与文本输出共用，保证两条通道的名称一致
    // 指标名须匹配 Prometheus [a-zA-Z_:][a-zA-Z0-9_:]*：拆驼峰、统一小写、其余非法字符（含保留给 recording rule 的冒号）改写为下划线。
    // 名称由内部 id/name 拼接，改写不会引入外部键冲突，故不像标签名那样抛错；首字符合法性由 qingzhou_ 前缀保证。
    public static String metricName(String providerId, Metric metric) {
        String raw = providerId + "_" + metric.getName(); // 避免不同 provider 的同名指标（比如 llm 和 ai_mcp_connector 都有 requests_total）撞族名
        String metricKey = raw.trim().replaceAll("([a-z0-9])([A-Z])", "$1_$2")
                .toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
        return "qingzhou_" + metricKey;
    }

    // 用 TreeMap：标签是集合，判重与输出均不应受插入顺序影响
    // 序列标识（指标名 + 标签集）：文本输出的判重与历史数据的分组共用同一口径
    public static Map<String, String> labelsOf(String id, Metric metric) {
        Map<String, String> labels = new TreeMap<>(metric.getLabels());
        labels.put("provider", id); // 让任何拿到标签集的地方都能独立识别来源，而不必从 name 反推
        return labels;
    }

    public static String seriesKey(String id, Metric metric) {
        // 按"序列"独立存历史环形缓冲的（每个序列一段 times/values），所以 key 必须同时包含"指标名 + 标签集"，
        // 否则同族不同维度的点会写进同一条缓冲，历史值互相覆盖、串线。
        return metricName(id, metric) + labelsOf(id, metric);
    }
}
