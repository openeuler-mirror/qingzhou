package qingzhou.store.impl.redis;

import java.util.Set;

import qingzhou.store.Cache;

/**
 * CacheStore 的 Redis 后端：TTL 由 SET ... PX 承载，原子语义由 Lua 脚本与 SET NX 承载。
 */
public final class RedisCache extends RedisSupport implements Cache {
    // INCR 与 PEXPIRE 合成一个原子脚本：只在首次自增时设置存活期
    private static final String INCR_EXPIRE =
            "local c=redis.call('INCR',KEYS[1]); if c==1 then redis.call('PEXPIRE',KEYS[1],ARGV[1]) end; return c";

    public RedisCache(RespClient client, String cacheName) {
        super(client, "cache", cacheName);
    }

    @Override
    public void put(String key, String value, long ttlMillis) {
        exec("SET", prefix + key, value, "PX", String.valueOf(ttlMillis));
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
    public long incrementAndGet(String key, long ttlMillis) {
        return (Long) exec("EVAL", INCR_EXPIRE, "1", prefix + key, String.valueOf(ttlMillis));
    }

    @Override
    public boolean setIfAbsent(String key, long ttlMillis) {
        return "OK".equals(exec("SET", prefix + key, "1", "PX", String.valueOf(ttlMillis), "NX"));
    }

    @Override
    public Set<String> keys() {
        return scanKeys(); // 过期由 redis 自行删除，扫出来的都是未过期的
    }
}
