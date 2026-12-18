package qingzhou.store.impl.redis;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 公共基类：持有连接与 key 前缀 qingzhou:&lt;kind&gt;:&lt;name&gt;:，执行命令并包装 IO 异常。
 */
abstract class RedisSupport {
    final RespClient client;
    final String prefix;

    RedisSupport(RespClient client, String kind, String name) {
        this.client = client;
        this.prefix = "qingzhou:" + kind + ":" + name + ":";
    }

    final Object exec(String... args) {
        try {
            return client.command(args);
        } catch (IOException e) {
            throw new IllegalStateException("redis command failed: " + args[0], e);
        }
    }

    /**
     * 本前缀下的 key 集合，用 SCAN 游标增量遍历：KEYS 会阻塞单线程的 redis，不可用。
     * SCAN 可能重复返回同一个 key，集合天然去重；redis 不返回已过期的 key。
     */
    @SuppressWarnings("unchecked")
    final Set<String> scanKeys() {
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
