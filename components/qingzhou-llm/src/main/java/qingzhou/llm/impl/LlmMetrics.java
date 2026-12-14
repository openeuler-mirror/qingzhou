package qingzhou.llm.impl;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * LLM 调用口径的唯一写入口：ChatModel 按请求创建，计数只能落在 bundle 级单例上；
 * 压缩期摘要走同步调用，故统计不能挂在会话监听器上，否则 token 与调用量会系统性低估。
 * 同步与流式两条路径、impl 与 impl.openai 两个包共用，故置于 impl 包。
 */
public final class LlmMetrics {
    private static final AtomicLong REQUESTS = new AtomicLong();
    private static final AtomicLong RETRIES = new AtomicLong();
    private static final AtomicLong STREAM_INTERRUPTIONS = new AtomicLong();
    private static final AtomicLong STREAM_PARSE_FAILURES = new AtomicLong();
    private static final AtomicLong PROMPT_TOKENS = new AtomicLong();
    private static final AtomicLong COMPLETION_TOKENS = new AtomicLong();
    private static final AtomicLong TOOL_ITERATIONS = new AtomicLong();
    private static final AtomicLong TOOL_CALLS = new AtomicLong();
    // 失败原因取值域为 HTTP 状态码加固定字面量，基数受控
    private static final Map<String, AtomicLong> FAILURES = new ConcurrentHashMap<>();
    // 截断类别为固定字面量：截断量即「输入被压缩」的规模，提示词与工具结果的真实体积由此可推
    private static final Map<String, AtomicLong> TRUNCATIONS = new ConcurrentHashMap<>();

    private LlmMetrics() {
    }

    public static void request() {
        REQUESTS.incrementAndGet();
    }

    public static void retry() {
        RETRIES.incrementAndGet();
    }

    public static void streamInterruption() {
        STREAM_INTERRUPTIONS.incrementAndGet();
    }

    public static void streamParseFailure() {
        STREAM_PARSE_FAILURES.incrementAndGet();
    }

    public static void failure(String reason) {
        FAILURES.computeIfAbsent(reason, key -> new AtomicLong()).incrementAndGet();
    }

    public static void toolIteration() {
        TOOL_ITERATIONS.incrementAndGet();
    }

    public static void toolCall() {
        TOOL_CALLS.incrementAndGet();
    }

    public static void truncation(String kind) {
        TRUNCATIONS.computeIfAbsent(kind, key -> new AtomicLong()).incrementAndGet();
    }

    // 仅流式响应携带 usage；同步调用不解析用量，故不计入
    public static void usage(int promptTokens, int completionTokens) {
        PROMPT_TOKENS.addAndGet(promptTokens);
        COMPLETION_TOKENS.addAndGet(completionTokens);
    }

    public static long requests() {
        return REQUESTS.get();
    }

    public static long retries() {
        return RETRIES.get();
    }

    public static long streamInterruptions() {
        return STREAM_INTERRUPTIONS.get();
    }

    public static long streamParseFailures() {
        return STREAM_PARSE_FAILURES.get();
    }

    public static long promptTokens() {
        return PROMPT_TOKENS.get();
    }

    public static long completionTokens() {
        return COMPLETION_TOKENS.get();
    }

    public static long toolIterations() {
        return TOOL_ITERATIONS.get();
    }

    public static long toolCalls() {
        return TOOL_CALLS.get();
    }

    public static Map<String, Long> failures() {
        return snapshot(FAILURES);
    }

    public static Map<String, Long> truncations() {
        return snapshot(TRUNCATIONS);
    }

    private static Map<String, Long> snapshot(Map<String, AtomicLong> source) {
        Map<String, Long> copy = new HashMap<>();
        source.forEach((key, count) -> copy.put(key, count.get()));
        return Collections.unmodifiableMap(copy);
    }
}
