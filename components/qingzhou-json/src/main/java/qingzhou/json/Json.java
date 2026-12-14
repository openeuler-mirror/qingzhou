package qingzhou.json;

public interface Json {
    String toJson(Object src) throws Exception;

    /**
     * 带缩进换行的 JSON，仅用于人工阅读的展示场景；报文与持久化仍用 {@link #toJson(Object)}。
     */
    String toJsonPretty(Object src) throws Exception;

    /**
     * 仅输出与 DTO 初值不同的字段，缺省字段由消费方反序列化时按初值补齐，用于减小报文体积。
     * 前提是消费方反序列化到同一 DTO 类型，且字段名与 JSON 属性名一致；DTO 初值由此成为线上契约。
     */
    String toJsonNonDefault(Object src) throws Exception;

    <T> T fromJson(String json, Class<T> classOfT) throws Exception;
}
