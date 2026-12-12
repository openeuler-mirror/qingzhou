package qingzhou.store.impl;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.store.CacheStore;
import qingzhou.store.Store;

/**
 * 工厂自身的约束：名字白名单（路径逃逸/保留名）、配置启动期 fail-fast、同名同实例。
 * 不起 OSGi 容器，直接 new + init，与外部夹具的用法一致。
 */
public class StoreFactoryImplTest {

    @Test
    public void illegalNames_rejectedForBothStoreAndCache() {
        StoreFactoryImpl factory = activated(memoryConfig());
        try {
            String[] illegal = {null, "", " ", ".", "..", "a.b", "a/b", "a\\b", "a:b",
                    "a*b", "a?b", "a[b", "a]b", "a\0b", "a b", " name", "name ",
                    "中文名", "CON", "nul", "Com1", "LPT9", repeat('a', 65)};
            for (String name : illegal) {
                expectIllegalName(factory, name);
            }
        } finally {
            factory.deactivate();
        }
    }

    @Test
    public void legalNames_sameNameYieldsSameInstance() {
        StoreFactoryImpl factory = activated(memoryConfig());
        try {
            for (String name : new String[]{"qingzhou-ai-memory", "A_b-1", repeat('a', 64)}) {
                Store store = factory.getStore(name);
                Assert.assertSame(factory.getStore(name), store, "同名 store 必须是同一实例");
                CacheStore cache = factory.getCacheStore(name);
                Assert.assertSame(factory.getCacheStore(name), cache, "同名 cache 必须是同一实例");
            }
            Assert.assertNotSame(factory.getStore("a"), factory.getStore("b"), "异名 store 不得串用");
        } finally {
            factory.deactivate();
        }
    }

    @Test
    public void illegalBackend_failsAtInit() {
        Map<String, String> config = memoryConfig();
        config.put("store", "memroy");
        try {
            new StoreFactoryImpl().init(config);
            Assert.fail("非法后端应在启动时报错，不得静默按内存处理");
        } catch (IllegalArgumentException expected) {
            Assert.assertTrue(expected.getMessage().contains("store"), expected.getMessage());
        }
    }

    @Test
    public void redisTimeout_outOfRangeOrTypo_failsAtInit() {
        // 3000000 是"毫秒当秒填"的典型笔误：旧实现 *1000 溢出 int，首次建连才炸且不带配置项名
        for (String value : new String[]{"0", "-1", "301", "abc", "3000000"}) {
            Map<String, String> config = new HashMap<>();
            config.put("store", "redis");
            config.put("redis_timeout_seconds", value);
            try {
                new StoreFactoryImpl().init(config);
                Assert.fail("redis_timeout_seconds=" + value + " 应在启动时报错");
            } catch (IllegalArgumentException expected) {
                Assert.assertTrue(expected.getMessage().contains("redis_timeout_seconds"),
                        "报错须带配置项名: " + expected.getMessage());
            }
        }
    }

    @Test
    public void redisTimeout_boundaryAccepted_withoutRedisAvailable() {
        // RespClient 懒连接：合法配置应允许在 Redis 尚未就绪时完成激活
        for (String value : new String[]{"1", "300"}) {
            Map<String, String> config = new HashMap<>();
            config.put("store", "redis");
            config.put("redis_timeout_seconds", value);
            StoreFactoryImpl factory = new StoreFactoryImpl();
            factory.init(config);
            Assert.assertNotNull(factory.getStore("x"));
            factory.deactivate();
        }
    }

    @Test
    public void sweepInterval_mustBePositive() {
        Map<String, String> config = memoryConfig();
        config.put("sweep_interval_seconds", "0");
        try {
            new StoreFactoryImpl().init(config);
            Assert.fail("sweep_interval_seconds=0 应在启动时报错");
        } catch (IllegalArgumentException expected) {
            Assert.assertTrue(expected.getMessage().contains("sweep_interval_seconds"), expected.getMessage());
        }
    }

    @Test
    public void fileBackend_landsUnderInstanceDirAndSharesInstance() throws Exception {
        Path instanceDir = Files.createTempDirectory("qingzhou-store-test");
        Map<String, String> config = new HashMap<>();
        config.put("store", "file");
        config.put("qingzhou.instance", instanceDir.toString());
        StoreFactoryImpl factory = activated(config);
        try {
            Store store = factory.getStore("alpha");
            Assert.assertSame(factory.getStore("alpha"), store, "file 后端同名 store 也必须是同一实例");
            store.put("k", "v");
            Assert.assertEquals(store.get("k"), "v");
            Path keyFile = instanceDir.resolve("data/store/alpha/k");
            Assert.assertTrue(Files.isRegularFile(keyFile), "数据应落在 instanceDir/data/store/<name> 下");
            Assert.assertEquals(new String(Files.readAllBytes(keyFile), StandardCharsets.UTF_8), "v");
        } finally {
            factory.deactivate();
            deleteRecursively(instanceDir);
        }
    }

    private static void expectIllegalName(StoreFactoryImpl factory, String name) {
        try {
            factory.getStore(name);
            Assert.fail("getStore 应拒绝非法名字: " + name);
        } catch (IllegalArgumentException expected) {
            // 期望路径
        }
        try {
            factory.getCacheStore(name);
            Assert.fail("getCacheStore 应拒绝非法名字: " + name);
        } catch (IllegalArgumentException expected) {
            // 期望路径
        }
    }

    private static StoreFactoryImpl activated(Map<String, String> config) {
        StoreFactoryImpl factory = new StoreFactoryImpl();
        factory.init(config);
        return factory;
    }

    private static Map<String, String> memoryConfig() {
        Map<String, String> config = new HashMap<>();
        config.put("store", "memory");
        return config;
    }

    private static String repeat(char c, int times) {
        StringBuilder builder = new StringBuilder(times);
        for (int i = 0; i < times; i++) builder.append(c);
        return builder.toString();
    }

    private static void deleteRecursively(Path dir) throws IOException {
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException ignored) {
                }
            });
        }
    }
}