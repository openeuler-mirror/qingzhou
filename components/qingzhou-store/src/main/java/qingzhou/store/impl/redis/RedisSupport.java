package qingzhou.store.impl.redis;

import java.io.IOException;

/**
 * Redis 后端的公共部分：连接持有、key 前缀与命令执行。
 * 前缀带产品根命名空间与用途段（qingzhou:store:&lt;name&gt;: / qingzhou:cache:&lt;name&gt;:），
 * 避免与目标实例上的其它业务 key 混用，也避免不同 Store 之间前缀互相包含。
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

    static void checkKey(String key) {
        if (key == null || key.isEmpty()) throw new IllegalArgumentException("cache key must not be empty");
    }

    static void checkTtl(long ttlMillis) {
        if (ttlMillis <= 0) throw new IllegalArgumentException("cache ttl must be positive: " + ttlMillis);
    }
}
