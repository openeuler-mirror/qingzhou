package qingzhou.store.impl;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import qingzhou.store.Store;

/**
 * Store 的 Redis 后端：持久 KV 的跨节点共享实现，按 qingzhou:store:&lt;name&gt;: 前缀隔离。
 */
final class RedisStore extends RedisSupport implements Store {
    RedisStore(RespClient client, String storeName) {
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
    public boolean contains(String key) {
        Object result = exec("EXISTS", prefix + key);
        return result instanceof Long && (Long) result > 0;
    }

    @SuppressWarnings("unchecked")
    @Override
    public Set<String> keys() {
        Set<String> keys = new HashSet<>();
        String cursor = "0";
        do { // 用 SCAN 增量遍历：KEYS 在大库上会阻塞 Redis 服务端
            List<Object> reply = (List<Object>) exec("SCAN", cursor, "MATCH", prefix + "*", "COUNT", "512");
            cursor = (String) reply.get(0);
            for (Object key : (List<Object>) reply.get(1)) {
                keys.add(((String) key).substring(prefix.length()));
            }
        } while (!"0".equals(cursor));
        return keys;
    }
}
