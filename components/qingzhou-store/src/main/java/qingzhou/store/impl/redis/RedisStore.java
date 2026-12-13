package qingzhou.store.impl.redis;

import qingzhou.store.Store;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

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

    @SuppressWarnings("unchecked")
    @Override
    public Set<String> keys() {
        Set<String> keys = new HashSet<>();
        String cursor = "0";
        do {
            List<Object> reply = (List<Object>) exec("SCAN", cursor, "MATCH", prefix + "*", "COUNT", "512");
            cursor = (String) reply.get(0);
            for (Object key : (List<Object>) reply.get(1)) {
                keys.add(((String) key).substring(prefix.length()));
            }
        } while (!"0".equals(cursor));
        return keys;
    }
}
