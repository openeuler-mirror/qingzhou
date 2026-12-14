package qingzhou.ai.skill.mcp.connector;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * MCP 会话与工具缓存口径的唯一写入口：会话失效后只允许重连一次，重连频次即对端稳定性；
 * 工具清单首次拉取后永久缓存，其条目数决定注入提示词的工具规模。
 */
final class McpSkillMetrics {
    private static final AtomicLong REQUESTS = new AtomicLong();
    private static final AtomicLong RECONNECTS = new AtomicLong();
    private static final Map<String, AtomicLong> FAILURES = new ConcurrentHashMap<>();

    private McpSkillMetrics() {
    }

    static void request() {
        REQUESTS.incrementAndGet();
    }

    static void reconnect() {
        RECONNECTS.incrementAndGet();
    }

    static void failure(String reason) {
        FAILURES.computeIfAbsent(reason, key -> new AtomicLong()).incrementAndGet();
    }

    static long requests() {
        return REQUESTS.get();
    }

    static long reconnects() {
        return RECONNECTS.get();
    }

    static Map<String, AtomicLong> failures() {
        return FAILURES;
    }
}
