package qingzhou.store.impl.memory;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import qingzhou.store.Cache;
import qingzhou.store.impl.StoreMetrics;
import qingzhou.store.impl.Sweepable;

/**
 * 进程内的 CacheStore：值与其到期时刻封装在同一条记录里，避免"数据 + TTL"两张表分离导致的丢更新
 * （自增写入新值后，清扫按旧 TTL 把新值删掉）。过期在读取时惰性判定，后台清扫只负责回收内存，
 * 因此可见性不依赖清扫周期。
 */
public final class MemoryCache implements Cache, Sweepable {
    private static final class Entry {
        private final String value;
        private final long expiresAt;

        private Entry(String value, long expiresAt) {
            this.value = value;
            this.expiresAt = expiresAt;
        }

        private boolean expired(long now) {
            return expiresAt <= now;
        }
    }

    private final Map<String, Entry> data = new ConcurrentHashMap<>();

    @Override
    public void put(String key, String value, long ttlMillis) {
        checkKey(key);
        if (value == null) throw new IllegalArgumentException("cache value must not be null, key: " + key);
        if (data.put(key, new Entry(value, deadline(ttlMillis))) == null) StoreMetrics.memoryEntryAdded();
    }

    @Override
    public String get(String key) {
        checkKey(key);
        Entry entry = data.get(key);
        if (entry == null) return null;
        if (entry.expired(System.currentTimeMillis())) {
            if (data.remove(key, entry)) {
                StoreMetrics.memoryEntryRemoved();
                return null;
            }
            // 条件删除失败说明并发写入了新值：以最新值为准，避免把刚刷新的值读成过期
            Entry latest = data.get(key);
            return latest == null || latest.expired(System.currentTimeMillis()) ? null : latest.value;
        }
        return entry.value;
    }

    @Override
    public void delete(String key) {
        checkKey(key);
        if (data.remove(key) != null) StoreMetrics.memoryEntryRemoved();
    }

    @Override
    public long incrementAndGet(String key, long ttlMillis) {
        checkKey(key);
        checkTtl(ttlMillis);
        Entry next = data.compute(key, (k, entry) -> {
            long now = System.currentTimeMillis();
            if (entry == null) {
                StoreMetrics.memoryEntryAdded();
                return new Entry("1", deadline(ttlMillis, now)); // 首次写入：设置存活期
            }
            if (entry.expired(now)) {
                return new Entry("1", deadline(ttlMillis, now)); // 窗口已过期：从 1 重启并重设存活期
            }
            long count = parse(entry.value, k);
            return new Entry(String.valueOf(count == Long.MAX_VALUE ? count : count + 1), entry.expiresAt); // 窗口内保留原到期时刻
        });
        return parse(next.value, key);
    }

    @Override
    public boolean setIfAbsent(String key, long ttlMillis) {
        checkKey(key);
        checkTtl(ttlMillis);
        AtomicBoolean created = new AtomicBoolean();
        data.compute(key, (k, entry) -> {
            long now = System.currentTimeMillis();
            if (entry == null || entry.expired(now)) {
                if (entry == null) StoreMetrics.memoryEntryAdded();
                created.set(true);
                return new Entry("1", deadline(ttlMillis, now));
            }
            return entry; // 已登记且未过期：保持原值与原存活期
        });
        return created.get();
    }

    @Override
    public Set<String> keys() {
        long now = System.currentTimeMillis();
        Set<String> keys = new HashSet<>();
        for (Map.Entry<String, Entry> item : data.entrySet()) {
            if (!item.getValue().expired(now)) keys.add(item.getKey());
        }
        return keys;
    }

    @Override
    public void sweepExpired() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Entry> item : data.entrySet()) {
            Entry entry = item.getValue();
            if (entry.expired(now) && data.remove(item.getKey(), entry)) StoreMetrics.memoryEntryRemoved();
        }
    }

    private static void checkKey(String key) {
        if (key == null || key.isEmpty()) throw new IllegalArgumentException("cache key must not be empty");
    }

    private static void checkTtl(long ttlMillis) {
        if (ttlMillis <= 0) throw new IllegalArgumentException("cache ttl must be positive: " + ttlMillis);
    }

    private static long deadline(long ttlMillis) {
        return deadline(ttlMillis, System.currentTimeMillis());
    }

    // 饱和加法：超大 ttl 视为永不过期，避免溢出成负数导致写入即过期
    private static long deadline(long ttlMillis, long now) {
        checkTtl(ttlMillis);
        return ttlMillis > Long.MAX_VALUE - now ? Long.MAX_VALUE : now + ttlMillis;
    }

    private static long parse(String value, String key) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("cache value is not a number, key: " + key, e);
        }
    }
}
