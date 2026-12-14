package qingzhou.ai.memory.impl;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 记忆降级口径的唯一写入口：硬截断与配额淘汰都是「容量已不足」的既成事实，
 * 只记日志无法回答「最近是否一直在丢历史」。
 */
final class MemoryMetrics {
    private static final AtomicLong HARD_TRUNCATIONS = new AtomicLong();
    private static final AtomicLong ARCHIVED = new AtomicLong();
    private static final AtomicLong DELETED = new AtomicLong();

    private MemoryMetrics() {
    }

    static void hardTruncation() {
        HARD_TRUNCATIONS.incrementAndGet();
    }

    static void archived() {
        ARCHIVED.incrementAndGet();
    }

    static void deleted() {
        DELETED.incrementAndGet();
    }

    static long hardTruncations() {
        return HARD_TRUNCATIONS.get();
    }

    static long archivedCount() {
        return ARCHIVED.get();
    }

    static long deletedCount() {
        return DELETED.get();
    }
}
