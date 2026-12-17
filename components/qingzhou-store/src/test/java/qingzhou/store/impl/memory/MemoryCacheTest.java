package qingzhou.store.impl.memory;

import java.util.Collections;
import java.util.Set;

import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * 进程内 CacheStore 的语义约束：与 Redis 后端必须一致的三条——
 * 自增不刷新存活期、过期即不可见、占位只在首次成功。
 */
public class MemoryCacheTest {
    @Test
    public void incrementAndGet_doesNotRefreshTtl() throws Exception {
        MemoryCache cache = new MemoryCache();
        Assert.assertEquals(cache.incrementAndGet("k", 400), 1L);
        Thread.sleep(100);
        Assert.assertEquals(cache.incrementAndGet("k", 400), 2L, "未到期时应继续累加");
        Thread.sleep(400); // 距首次写入 500ms，首次设定的存活期已过
        Assert.assertNull(cache.get("k"), "自增不得刷新存活期，否则固定计数窗口永不重置");
    }

    @Test
    public void incrementAndGet_afterExpiry_restartsFromOne() throws Exception {
        MemoryCache cache = new MemoryCache();
        Assert.assertEquals(cache.incrementAndGet("k", 60), 1L);
        Assert.assertEquals(cache.incrementAndGet("k", 60), 2L);
        Thread.sleep(150);
        Assert.assertEquals(cache.incrementAndGet("k", 60), 1L, "过期后应从 1 重新计数");
    }

    @Test
    public void setIfAbsent_onlyFirstWinsAndDoesNotExtendTtl() throws Exception {
        MemoryCache cache = new MemoryCache();
        Assert.assertTrue(cache.setIfAbsent("nonce", 400));
        Thread.sleep(100);
        Assert.assertFalse(cache.setIfAbsent("nonce", 400), "已登记且未过期时不得再次成功");
        Thread.sleep(400); // 距首次登记 500ms：失败的那次不得延长存活期
        Assert.assertTrue(cache.setIfAbsent("nonce", 400), "过期后应允许重新登记");
    }

    @Test
    public void get_hidesExpiredValueBeforeSweep() throws Exception {
        MemoryCache cache = new MemoryCache();
        cache.put("k", "v", 60);
        Thread.sleep(150);
        Assert.assertNull(cache.get("k"), "过期判定不得依赖后台清扫是否已运行");
    }

    @Test
    public void sweep_removesExpiredEntries() throws Exception {
        MemoryCache cache = new MemoryCache();
        cache.put("k", "v", 60);
        Thread.sleep(150);
        cache.sweepExpired();
        Assert.assertNull(cache.get("k"));
    }

    @Test
    public void keys_hidesExpiredEntriesBeforeSweep() throws Exception {
        MemoryCache cache = new MemoryCache();
        cache.put("live", "v", 10_000);
        cache.put("dead", "v", 60);
        Thread.sleep(150);
        Assert.assertEquals(cache.keys(), Collections.singleton("live"), "过期 key 视同不存在，不得出现在 keys() 里");
    }

    @Test
    public void keys_returnsSnapshot() {
        MemoryCache cache = new MemoryCache();
        cache.put("k", "v", 10_000);
        Set<String> keys = cache.keys();
        cache.put("k2", "v", 10_000);
        Assert.assertEquals(keys, Collections.singleton("k"), "返回的应是快照，不随后续写入变化");
    }

    @Test
    public void incrementAndGet_rejectsNonNumericValue() {
        MemoryCache cache = new MemoryCache();
        cache.put("k", "abc", 10_000);
        try {
            cache.incrementAndGet("k", 10_000);
            Assert.fail("非数字值应拒绝自增");
        } catch (IllegalStateException expected) {
            Assert.assertEquals("abc", cache.get("k"), "失败的自增不得改变原值");
        }
    }

    @Test
    public void ttl_mustBePositive() {
        MemoryCache cache = new MemoryCache();
        try {
            cache.put("k", "v", 0);
            Assert.fail("ttl<=0 应视为调用错误");
        } catch (IllegalArgumentException expected) {
            Assert.assertNull(cache.get("k"));
        }
    }
}
