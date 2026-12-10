package qingzhou.store.impl;

import java.io.File;
import java.nio.file.Paths;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import qingzhou.common.Configs;
import qingzhou.store.CacheStore;
import qingzhou.store.Store;
import qingzhou.store.StoreFactory;

@Component(configurationPid = "qingzhou-store")
public class StoreFactoryImpl implements StoreFactory {
    private static final String[] BACKENDS = {"memory", "file", "redis"};
    private final Map<String, Store> stores = new ConcurrentHashMap<>();
    private final Map<String, CacheStore> caches = new ConcurrentHashMap<>();
    private String backend;
    private String instanceDir;
    private RespClient redisClient;
    private ExpirySweeper sweeper;

    @Activate
    public void init(Map<String, String> config) {
        Configs configs = new Configs(config);
        // 只认 memory/file/redis：非法值若静默按内存处理，重启后数据全部丢失且无从察觉
        backend = configs.enumValue("store", BACKENDS, "memory");
        instanceDir = config.get("qingzhou.instance");
        if ("file".equals(backend) && (instanceDir == null || instanceDir.trim().isEmpty())) {
            throw new IllegalArgumentException("store=file requires qingzhou.instance to be configured");
        }
        if ("redis".equals(backend)) {
            String host = configs.getOrDefault("redis_host", "127.0.0.1");
            int port = (int) configs.between("redis_port", 1L, 65535L, 6379L);
            int timeoutSeconds = configs.atLeast("redis_timeout_seconds", 1, 2);
            String password = configs.getOrDefault("redis_password", "");
            int db = (int) configs.between("redis_db", 0L, 15L, 0L);
            redisClient = new RespClient(host, port, timeoutSeconds * 1000, password, db);
        }
        // 只有进程内缓存需要周期清扫（file 后端的 cache 也是进程内实现）；redis 由 PEXPIRE 自行过期
        if (!"redis".equals(backend)) {
            sweeper = new ExpirySweeper();
            long sweepIntervalSeconds = configs.atLeast("sweep_interval_seconds", 1, 1);
            sweeper.schedule(this::sweepExpired, sweepIntervalSeconds * 1000);
        }
    }

    @Deactivate
    public void deactivate() {
        if (sweeper != null) {
            sweeper.shutdown();
            sweeper = null;
        }
        if (redisClient != null) {
            redisClient.close();
            redisClient = null;
        }
        stores.clear();
        caches.clear();
    }

    @Override
    public Store getStore(String storeName) {
        // 名字来自其它 bundle：file 后端拼进文件路径，redis 后端作 key 前缀，须防止逃逸、空名与前缀串用
        validateName("store", storeName);
        // 同名 store 是同一份数据：memory 靠同一实例，file 靠同一目录，redis 靠同一前缀
        return stores.computeIfAbsent(storeName, this::buildStore);
    }

    @Override
    public CacheStore cache(String cacheName) {
        validateName("cache", cacheName);
        // 后端不支持协调语义时退化为进程内实现，而不是运行时抛异常：调用方无需感知后端
        return caches.computeIfAbsent(cacheName, this::buildCache);
    }

    private Store buildStore(String storeName) {
        switch (backend) {
            case "redis":
                return new RedisStore(redisClient, storeName);
            case "file":
                return buildFileStore(Paths.get(instanceDir, "data/store", storeName).toFile());
            default:
                return buildMemoryStore();
        }
    }

    private CacheStore buildCache(String cacheName) {
        if ("redis".equals(backend)) return new RedisCache(redisClient, cacheName);
        return new MemoryCache(); // Sweepable：由 sweeper 周期清扫
    }

    private void sweepExpired() {
        sweep(stores.values());
        sweep(caches.values());
    }

    private static void sweep(Collection<?> values) {
        for (Object value : values) {
            if (!(value instanceof Sweepable)) continue;
            try {
                ((Sweepable) value).sweepExpired();
            } catch (RuntimeException e) {
                // 单个 store 异常不得终止周期任务：scheduleWithFixedDelay 下任务一旦抛出会被永久取消
                StoreMetrics.sweepFailed();
            }
        }
    }

    @Override
    public Store buildMemoryStore() {
        return new MemoryStore();
    }

    @Override
    public Store buildFileStore(File baseDir) {
        return new FileStore(baseDir);
    }

    /**
     * 名字约束：空名、路径逃逸、Redis key 前缀分隔符与 glob 元字符一律拒绝，
     * 否则 redis 后端的 keys() 会把其它 store 的 key 一起扫出来。
     */
    private static void validateName(String kind, String name) {
        if (name == null || name.trim().isEmpty() || !name.equals(name.trim())
                || name.contains("..") || name.contains("/") || name.contains("\\")
                || name.contains(":") || name.contains("*") || name.contains("?")
                || name.contains("[") || name.contains("]") || name.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("illegal " + kind + " name: " + name);
        }
    }
}
