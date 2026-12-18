package qingzhou.store.impl.redis;

import java.util.Set;

import qingzhou.store.Store;

/**
 * Store 的 Redis 后端：SET/GET/DEL，keys 用 SCAN 游标增量遍历。
 */
public final class RedisStore extends RedisSupport implements Store {
    public RedisStore(RespClient client, String storeName) {
        super(client, "store", storeName);
    }

    @Override
    public void put(String key, String value) {
        exec("SET", prefix + key, value);
    }

    @Override
    public String get(String key) {
        return (String) exec("GET", prefix + key);
    }

    @Override
    public void delete(String key) {
        exec("DEL", prefix + key);
    }

    @Override
    public Set<String> keys() {
        return scanKeys();
    }
}
