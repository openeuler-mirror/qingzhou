package qingzhou.engine.detection;

import java.io.File;
import java.util.*;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 探测事实缓存：目录列举、特征文件存在性、jar 产物判定这三类只读事实的进程级共享快照，带 30 秒缓存。
 * <p>
 * 与 {@link ProcessSnapshot} 同一定位：是读侧的共享数据源，不是探测器。由 {@link InstanceReconciler}
 * 作为进程级单例持有，与单线程执行器同寿命——所有探测任务串行执行，故缓存无需加锁。
 * 多个启用探测的应用各自跑一个收敛器，但扫描根、特征文件名与 jar 判定是同一份事实，
 * 共享后这些 IO 不随应用数量放大。
 * <p>
 * 只缓存"目录里有什么""某路径是否存在""某 jar 是不是 Spring Boot 包"这类原始事实，
 * 不缓存"哪个 bundle 发现了哪些实例"——各 bundle 的来源配置与判定组合不同，缓存结论会串味。
 * <p>
 * 缓存期为 30 秒而调度周期默认 5 秒，故事实可能落后文件系统至多一个缓存期：
 * 新装的目录最迟一个缓存期后被发现。
 */
public final class DetectionFacts {
    private static final DetectionFacts INSTANCE = new DetectionFacts();

    // 仅允许同包的收敛器持有：多份缓存会让每个应用各扫一遍同样的目录
    static DetectionFacts getInstance() {
        return INSTANCE;
    }

    // 探测调度为 5 秒一次，文件系统事实缓存须明显长于该周期
    private static final long CACHE_MILLIS = 30_000;
    // 键随扫描根内容与进程命令行变化增长（临时目录、pid），单表上限兜底，超限整表重来
    private static final int MAX_ENTRIES = 50_000;

    private final Map<String, Fact<List<File>>> childDirs = new HashMap<>();
    private final Map<String, Fact<Boolean>> existingFiles = new HashMap<>();
    private final Map<String, Fact<Boolean>> jarVerdicts = new HashMap<>();

    private DetectionFacts() {
    }

    /**
     * 每拍开头清一次过期条目：键集合随临时目录增长，光靠读取时替换会一直累积。
     */
    public void prune() {
        long now = System.currentTimeMillis();
        childDirs.values().removeIf(fact -> isExpired(fact, now));
        existingFiles.values().removeIf(fact -> isExpired(fact, now));
        jarVerdicts.values().removeIf(fact -> isExpired(fact, now));
    }

    /**
     * 目录的一级子目录；读不到（不存在、无权限、非目录）时为空列表。
     */
    public List<File> childDirs(File dir) {
        return lookup(childDirs, dir.getAbsolutePath(), () -> listDirs(dir)).value;
    }

    /**
     * 目录下是否存在任一特征文件——"是不是目标安装目录"的唯一判据。
     */
    public boolean hasFeatureFile(File dir, List<String> featureFileNames) {
        for (String name : featureFileNames) {
            String key = dir.getAbsolutePath() + File.separatorChar + name;
            if (lookup(existingFiles, key, () -> new File(dir, name).exists()).value) return true;
        }
        return false;
    }

    /**
     * jar 判定按"tag + 路径 + 长度 + 修改时间"缓存：同名 jar 被替换后键即变化，不必等缓存过期。
     * 判定规则仍由调用方给出，缓存不认识 Spring Boot；tag 区分判定规则——
     * 多个应用共享本缓存，同一 jar 在不同规则下的结论不得互相串味。
     */
    public boolean jarVerdict(String tag, File jarFile, Predicate<File> verdict) {
        String key = tag + '|' + jarFile.getAbsolutePath() + '|' + jarFile.length() + '|' + jarFile.lastModified();
        return lookup(jarVerdicts, key, () -> verdict.test(jarFile)).value;
    }

    private static List<File> listDirs(File dir) {
        File[] subs = dir.listFiles(File::isDirectory); // 契约约定：I/O 失败返回 null
        return subs == null ? Collections.emptyList() : Collections.unmodifiableList(Arrays.asList(subs));
    }

    private static <T> Fact<T> lookup(Map<String, Fact<T>> cache, String key, Supplier<T> loader) {
        long now = System.currentTimeMillis();
        Fact<T> fact = cache.get(key);
        if (fact == null || isExpired(fact, now)) {
            if (cache.size() >= MAX_ENTRIES) cache.clear();
            fact = new Fact<>(loader.get(), now);
            cache.put(key, fact);
        }
        return fact;
    }

    private static boolean isExpired(Fact<?> fact, long now) {
        return now - fact.loadedAt >= CACHE_MILLIS;
    }

    private static final class Fact<T> {
        private final T value;
        private final long loadedAt;

        private Fact(T value, long loadedAt) {
            this.value = value;
            this.loadedAt = loadedAt;
        }
    }
}
