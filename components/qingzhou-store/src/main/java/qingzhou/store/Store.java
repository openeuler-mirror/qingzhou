package qingzhou.store;

import java.util.Set;

/**
 * 持久 KV：跨重启保留的业务数据，memory/file/redis 三种后端统一实现；带存活期的临时数据见 {@link CacheStore}。
 */
public interface Store {
    void put(String key, String value);

    String get(String key);

    void delete(String key);

    Set<String> keys();
}
