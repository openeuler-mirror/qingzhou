package qingzhou.monitor.api;

import java.util.*;

/**
 * 单个监控指标样本：进程内由 of(...) 构造，跨实例时作为 JSON 报文元素收发。
 * name 不含 qingzhou_ 前缀，前缀由端点渲染时单点补齐。
 * 展示文案不在样本内，由指标渲染层按 name 集中解析，避免把某一语言的文案固化进采集数据。
 */
public final class Metric {
    public enum Type {
        GAUGE, COUNTER
    }

    private String name;
    private double value;
    private Type type;
    private Map<String, String> labels;

    // 契约适配：Json 只有 Class<T> 重载且 Jackson 注解包未导出，只能按 JavaBean 约定反序列化
    public Metric() {
    }

    private Metric(String name, double value, Type type, Map<String, String> labels) {
        this.name = name;
        this.value = value;
        this.type = type;
        this.labels = new LinkedHashMap<>(labels);
    }

    /**
     * 无维度样本
     */
    public static Metric of(String name, double value, Type type) {
        return of(name, value, type, Collections.emptyMap());
    }

    /**
     * 带维度样本；provider 标签由端点注入，同名标签以端点值为准。
     */
    public static Metric of(String name, double value, Type type, Map<String, String> labels) {
        return new Metric(name, value, type, labels);
    }

    public String getName() {
        return name;
    }

    public double getValue() {
        return value;
    }

    public Type getType() {
        return type;
    }

    /**
     * 维度集合；key 须匹配 [a-zA-Z_][a-zA-Z0-9_]* 且不得以 __ 开头，
     * 否则端点渲染时抛 IllegalArgumentException，避免污染整段 exposition。
     */
    public Map<String, String> getLabels() {
        return labels;
    }

    // 契约适配：setter 仅供反序列化使用，进程内一律经 of(...) 构造；不实现 equals/hashCode，
    // 保持 HashSet 按引用判重，重复序列由渲染边界显式拦截
    public void setName(String name) {
        this.name = name;
    }

    public void setValue(double value) {
        this.value = value;
    }

    public void setType(Type type) {
        this.type = type;
    }

    public void setLabels(Map<String, String> labels) {
        this.labels = labels;
    }
}
