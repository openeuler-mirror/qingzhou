package qingzhou.store.impl.redis;

import java.io.IOException;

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
}
