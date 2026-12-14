package qingzhou.monitor;

import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.Metrics;

import java.util.*;
import java.util.regex.Pattern;

final class PrometheusFormat {
    static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";
    private static final Pattern LABEL_NAME = Pattern.compile("[a-zA-Z_][a-zA-Z0-9_]*");

    /**
     * 同名指标类型冲突、同一序列重复出现，均属编程错误，直接抛出。
     * 展示文案按指标全名统一查表，不随样本携带，因此同名说明必然一致，无需再判冲突。
     */
    static String render(Metrics metrics, String lang) {
        Map<String, Metric.Type> types = new LinkedHashMap<>();
        Map<String, String> helps = new LinkedHashMap<>();
        Set<String> series = new HashSet<>();
        Map<String, StringBuilder> bodies = new LinkedHashMap<>();

        for (Map.Entry<String, Set<Metric>> entry : metrics.getMetricsByProvider().entrySet()) {
            String id = entry.getKey();
            for (Metric metric : entry.getValue()) {
                String name = SeriesNaming.metricName(id, metric);

                Metric.Type registeredType = types.putIfAbsent(name, metric.getType());
                if (registeredType != null && registeredType != metric.getType()) {
                    throw new IllegalStateException("conflicting metric type for " + name);
                }

                helps.putIfAbsent(name, MetricTextRegistry.findHelp(id, metric.getName(), lang));

                // 同族重复序列会被抓取端判为 duplicate sample 并丢弃整批，须在渲染边界拦下；族名已含 provider 前缀，跨 provider 不会误判
                Map<String, String> labels = SeriesNaming.labelsOf(id, metric);
                if (!series.add(name + labels)) {
                    throw new IllegalStateException("duplicate metric series: " + name + labels);
                }

                bodies.computeIfAbsent(name, key -> new StringBuilder())
                        .append(line(name, labels, metric.getValue())).append('\n');
            }
        }

        StringBuilder out = new StringBuilder();
        types.forEach((name, type) -> {
            // 空说明表示该指标族未维护文档，省略 HELP；HELP 须先于 TYPE 输出
            String help = helps.get(name);
            if (!help.isEmpty()) {
                out.append("# HELP ").append(name).append(' ').append(escapeHelp(help)).append('\n');
            }
            out.append("# TYPE ").append(name).append(' ').append(type.name().toLowerCase(Locale.ROOT)).append('\n')
                    .append(bodies.get(name));
        });
        return out.toString();
    }

    private static String line(String name, Map<String, String> labels, double value) {
        StringJoiner out = new StringJoiner(",", name + "{", "}");
        labels.forEach((key, labelValue) -> out.add(labelName(key) + "=\"" + escapeLabelValue(labelValue) + "\""));
        return out + " " + value;
    }

    // 非法 label 名会污染整段 exposition，在渲染边界一次性校验并抛错；不做静默改写以免引发键冲突
    private static String labelName(String key) {
        if (!LABEL_NAME.matcher(key).matches() || key.startsWith("__"))
            throw new IllegalArgumentException("illegal label name: " + key);
        return key;
    }

    private static String escapeLabelValue(String value) {
        // \r 改空格：Prometheus 只接受 \\、\"、\n 三种转义，直接输出 \r 会让样本解析失败
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", " ");
    }

    private static String escapeHelp(String help) {
        // HELP 文本只接受 \\ 与 \n 两种转义，引号无需转义；\r 改空格以免行内回车破坏解析
        return help.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", " ");
    }
}
