package qingzhou.store.impl;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Iterator;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import qingzhou.store.impl.file.FileStore;

/**
 * 存储规模口径的唯一写入口：MemoryStore/MemoryCache 无容量上限、FileStore 的临时文件在进程崩溃后无人回收，
 * 二者都只随时间单向前进，条目数因此是唯一可用于告警的表征。sweep 失败单独计数：
 * 周期任务一旦抛出会被调度器取消，必须有指标能暴露"TTL 清理已停摆"。
 */
public final class StoreMetrics {
    private static final AtomicLong MEMORY_ENTRIES = new AtomicLong();
    private static final AtomicLong SCAN_FAILURES = new AtomicLong();
    private static final AtomicLong SWEEP_FAILURES = new AtomicLong();
    // 弱引用注册：实例由调用方创建与丢弃，指标不得延长其生命周期
    private static final Set<FileStore> FILE_STORES = Collections.synchronizedSet(
            Collections.newSetFromMap(new WeakHashMap<FileStore, Boolean>()));

    private StoreMetrics() {
    }

    public static void memoryEntryAdded() {
        MEMORY_ENTRIES.incrementAndGet();
    }

    public static void memoryEntryRemoved() {
        MEMORY_ENTRIES.decrementAndGet();
    }

    public static void fileStoreOpened(FileStore store) {
        FILE_STORES.add(store);
    }

    static long memoryEntries() {
        return MEMORY_ENTRIES.get();
    }

    static long scanFailures() {
        return SCAN_FAILURES.get();
    }

    static void sweepFailed() {
        SWEEP_FAILURES.incrementAndGet();
    }

    static long sweepFailures() {
        return SWEEP_FAILURES.get();
    }

    static int fileStores() {
        return FILE_STORES.size();
    }

    /**
     * 文件存储键数与残留临时文件数：一次目录列举同时得到两者，崩溃残留只有在此处才可见。
     */
    static FileUsage fileUsage() {
        long keys = 0;
        long tempFiles = 0;
        FileStore[] stores;
        synchronized (FILE_STORES) {
            stores = FILE_STORES.toArray(new FileStore[0]);
        }
        for (FileStore store : stores) {
            Path dir = store.dir();
            if (!Files.isDirectory(dir)) continue;
            try (Stream<Path> files = Files.list(dir)) {
                Iterator<Path> iterator = files.iterator();
                while (iterator.hasNext()) {
                    String name = iterator.next().getFileName().toString();
                    if (name.startsWith(FileStore.TMP_FILE_PREFIX)) {
                        tempFiles++;
                    } else {
                        keys++;
                    }
                }
            } catch (IOException e) {
                // 列举失败不得中断整次抓取：以失败计数暴露，本轮该项不产出样本
                SCAN_FAILURES.incrementAndGet();
            }
        }
        return new FileUsage(keys, tempFiles);
    }

    static final class FileUsage {
        final long keys;
        final long tempFiles;

        FileUsage(long keys, long tempFiles) {
            this.keys = keys;
            this.tempFiles = tempFiles;
        }
    }
}
