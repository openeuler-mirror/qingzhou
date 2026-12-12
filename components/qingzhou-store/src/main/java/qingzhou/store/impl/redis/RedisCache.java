package qingzhou.store.impl.redis;

import qingzhou.store.CacheStore;

/**
 * CacheStore 的 Redis 后端：TTL 与原子语义由 Redis 命令承载，跨节点共享。
 * 时间单位统一毫秒（SET ... PX / PEXPIRE），与进程内实现保持同一精度。
 */
public final class RedisCache extends RedisSupport implements CacheStore {
    // INCR 与设置过期合成一次脚本：只在首次写入时设置存活期，避免"自增成功、过期丢失"的中间态
    private static final String INCR_EXPIRE =
            "local c=redis.call('INCR',KEYS[1]); if c==1 then redis.call('PEXPIRE',KEYS[1],ARGV[1]) end; return c";

    public RedisCache(RespClient client, String cacheName) {
        super(client, "cache", cacheName);
    }

    @Override
    public void put(String key, String value, long ttlMillis) {
        checkKey(key);
        checkTtl(ttlMillis);
        if (value == null) throw new IllegalArgumentException("cache value must not be null, key: " + key);
        exec("SET", prefix + key, value, "PX", String.valueOf(ttlMillis));
    }

    @Override
    public String get(String key) {
        checkKey(key);
        return (String) exec("GET", prefix + key);
    }

    @Override
    public void delete(String key) {
        checkKey(key);
        exec("DEL", prefix + key);
    }

    @Override
    public long incrementAndGet(String key, long ttlMillis) {
        checkKey(key);
        checkTtl(ttlMillis);
        return (Long) exec("EVAL", INCR_EXPIRE, "1", prefix + key, String.valueOf(ttlMillis));
    }

    @Override
    public boolean setIfAbsent(String key, long ttlMillis) {
        checkKey(key);
        checkTtl(ttlMillis);
        return "OK".equals(exec("SET", prefix + key, "1", "PX", String.valueOf(ttlMillis), "NX"));
    }
}
