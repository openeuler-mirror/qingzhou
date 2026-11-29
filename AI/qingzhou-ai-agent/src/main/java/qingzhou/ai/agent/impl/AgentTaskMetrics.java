package qingzhou.ai.agent.impl;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 任务受理与失败口径的唯一写入口：任务表按条数封顶、线程池有界，二者被写满后
 * 只表现为「受理变慢且新任务被拒」，没有计数就无从区分瞬时高峰与容量不足。
 */
final class AgentTaskMetrics {
    private static final AtomicLong SUBMITTED = new AtomicLong();
    private static final AtomicLong SUCCEEDED = new AtomicLong();
    private static final AtomicLong CANCELLED = new AtomicLong();
    private static final Map<String, AtomicLong> FAILURES = new ConcurrentHashMap<>();

    private AgentTaskMetrics() {
    }

    static void submitted() {
        SUBMITTED.incrementAndGet();
    }

    static void succeeded() {
        SUCCEEDED.incrementAndGet();
    }

    static void cancelled() {
        CANCELLED.incrementAndGet();
    }

    static void failure(String reason) {
        FAILURES.computeIfAbsent(reason, key -> new AtomicLong()).incrementAndGet();
    }

    static long submittedCount() {
        return SUBMITTED.get();
    }

    static long succeededCount() {
        return SUCCEEDED.get();
    }

    static long cancelledCount() {
        return CANCELLED.get();
    }

    static Map<String, AtomicLong> failures() {
        return FAILURES;
    }
}
