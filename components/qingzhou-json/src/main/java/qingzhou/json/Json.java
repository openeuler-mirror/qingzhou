package qingzhou.json;

public interface Json {
    String toJson(Object src) throws Exception;

    /**
     * 带缩进换行的 JSON，仅用于人工阅读的展示场景；报文与持久化仍用 {@link #toJson(Object)}。
     */
    String toJsonPretty(Object src) throws Exception;

    <T> T fromJson(String json, Class<T> classOfT) throws Exception;
}
