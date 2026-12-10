package qingzhou.store;

import java.util.Set;

/**
 * 持久 KV：承载需要跨重启保留的业务数据（会话历史、客户端档案等）。
 * 只包含与时间无关的单 key 操作，三种后端（memory/file/redis）都必须完整实现。
 * 带存活期的计数与占位属于另一类契约，见 {@link CacheStore}。
 */
public interface Store {
    void put(String key, String value);

    String get(String key);

    void delete(String key);

    boolean contains(String key);

    Set<String> keys();
}
