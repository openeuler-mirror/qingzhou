package qingzhou.store.impl;

import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collection;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import qingzhou.common.Configs;
import qingzhou.store.CacheStore;
import qingzhou.store.Store;
import qingzhou.store.StoreFactory;
import qingzhou.store.impl.file.FileStore;
import qingzhou.store.impl.memory.MemoryCache;
import qingzhou.store.impl.memory.MemoryStore;
import qingzhou.store.impl.redis.RedisCache;
import qingzhou.store.impl.redis.RedisStore;
import qingzhou.store.impl.redis.RespClient;

@Component(configurationPid = "qingzhou-store")
public class StoreFactoryImpl implements StoreFactory {
    // 名字白名单：file 后端拼进文件路径、redis 后端作 key 前缀。
    // 黑名单挡不住 "."（规范化后落到公共父目录，打穿 store 间隔离）这类边角，白名单一次封死
    private static final Pattern NAME_PATTERN = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    // Windows 设备名不分大小写均为保留名，落在白名单字符集内，须单独拒绝
    private static final Pattern WINDOWS_RESERVED_NAME = Pattern.compile("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])");

    private enum Backend {MEMORY, FILE, REDIS}

    private String instanceDir;
    private Backend backend;
    private RespClient redisClient;

    private final Map<String, Store> stores = new ConcurrentHashMap<>();
    private final Map<String, CacheStore> caches = new ConcurrentHashMap<>();
    private ScheduledExecutorService sweeper;

    @Activate
    public void init(Map<String, String> config) {
        instanceDir = config.get("qingzhou.instance");

        Configs configs = new Configs(config);
        // 只认 memory/file/redis：非法值若静默按内存处理，重启后数据全部丢失且无从察觉
        // 配置值沿用历史小写契约（默认实例配置 store=file）；枚举名是大写，须转换后匹配
        String[] backends = Arrays.stream(Backend.values()).map(b -> b.name().toLowerCase(Locale.ROOT)).toArray(String[]::new);
        backend = Backend.valueOf(configs.enumValue("store", backends, "memory").toUpperCase(Locale.ROOT));

        if (backend == Backend.REDIS) {
            String host = configs.getOrDefault("redis_host", "127.0.0.1");
            int port = (int) configs.between("redis_port", 1L, 65535L, 6379L);
            // 上限 300s：*1000 不会溢出 int，且"毫秒当秒填"的笔误在启动时带配置项名报错，而非首次建连才炸
            int timeoutSeconds = (int) configs.between("redis_timeout_seconds", 1L, 300L, 2L);
            String password = configs.getOrDefault("redis_password", "");
            int db = (int) configs.between("redis_db", 0L, 15L, 0L);
            redisClient = new RespClient(host, port, timeoutSeconds * 1000, password, db);
        }

        // 只有进程内缓存需要周期清扫（file 后端的 cache 也是进程内实现）；redis 由 PEXPIRE 自行过期。
        // 读时惰性过期已保证可见性，清扫只负责回收内存，默认 30s 即可，避免每秒全量遍历
        if (backend != Backend.REDIS) {
            sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "store-expiry-sweep");
                t.setDaemon(true);
                return t;
            });
            long sweepIntervalSeconds = configs.atLeast("sweep_interval_seconds", 1, 30);
            long intervalMillis = sweepIntervalSeconds * 1000;
            sweeper.scheduleWithFixedDelay(this::sweepExpired, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
        }
    }

    @Deactivate
    public void deactivate() {
        if (sweeper != null) {
            sweeper.shutdownNow();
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
    public CacheStore getCacheStore(String storeName) {
        validateName("cache", storeName);
        // 后端不支持协调语义时退化为进程内实现，而不是运行时抛异常：调用方无需感知后端
        return caches.computeIfAbsent(storeName, this::buildCache);
    }

    private Store buildStore(String storeName) {
        switch (backend) {
            case REDIS:
                return new RedisStore(redisClient, storeName);
            case FILE:
                return new FileStore(Paths.get(instanceDir, "data/store", storeName).toFile());
            case MEMORY:
                return new MemoryStore();
            default:
                // 穷举后仍兜底抛错：新增后端漏写分支时立即暴露，绝不静默降级为内存
                throw new IllegalStateException("unsupported backend: " + backend);
        }
    }

    private CacheStore buildCache(String cacheName) {
        if (backend == Backend.REDIS) return new RedisCache(redisClient, cacheName);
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

    /**
     * 名字约束：白名单加 Windows 保留名。空名、路径逃逸、Redis key 前缀分隔符与 glob 元字符一律拒绝，
     * 否则 redis 后端的 keys() 会把其它 store 的 key 一起扫出来；
     * "." 之类的名字在 file 后端会规范化到公共父目录，打穿 store 间隔离。
     */
    private static void validateName(String kind, String name) {
        if (name == null || !NAME_PATTERN.matcher(name).matches()
                || WINDOWS_RESERVED_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("illegal " + kind + " name: " + name);
        }
    }
}
