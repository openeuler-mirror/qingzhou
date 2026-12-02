package qingzhou.http.server.impl;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 准入与认证拒绝口径的唯一写入口：原因取值域为固定枚举，基数受控。
 * 写入点分布在 impl 与 auth 两个包，采集点在同一 bundle，故收敛到单个 bundle 级单例。
 */
public final class HttpMetrics {
    static final String REASON_CONCURRENT = "concurrent";
    static final String REASON_STREAM = "stream";
    static final String REASON_MEMORY = "memory";
    static final String REASON_SOURCE = "source";
    static final String REASON_METHOD = "method";
    static final String REASON_PATH = "path";
    static final String REASON_ROUTE = "route";
    static final String REASON_CROSS_SITE = "cross_site";
    static final String REASON_BODY = "body";
    static final String REASON_UNSUPPORTED_BODY = "unsupported_body";
    static final String REASON_AUTH = "auth";
    static final String REASON_INTAKE_TIMEOUT = "intake_timeout";

    private static final Map<String, AtomicLong> REJECTIONS = new ConcurrentHashMap<>();
    private static final Map<String, AtomicLong> AUTH_FAILURES = new ConcurrentHashMap<>();
    private static final AtomicLong CONNECTION_REJECTIONS = new AtomicLong();

    private HttpMetrics() {
    }

    // 认证失败来自 auth 包，跨包调用
    public static void authFailure(String stage) {
        AUTH_FAILURES.computeIfAbsent(stage, key -> new AtomicLong()).incrementAndGet();
    }

    static void reject(String reason) {
        REJECTIONS.computeIfAbsent(reason, key -> new AtomicLong()).incrementAndGet();
    }

    static void connectionRejected() {
        CONNECTION_REJECTIONS.incrementAndGet();
    }

    static Map<String, Long> rejections() {
        return snapshot(REJECTIONS);
    }

    static Map<String, Long> authFailures() {
        return snapshot(AUTH_FAILURES);
    }

    static long connectionRejections() {
        return CONNECTION_REJECTIONS.get();
    }

    // 采集侧无需再持锁：ConcurrentHashMap 的弱一致快照足以表征累计口径
    private static Map<String, Long> snapshot(Map<String, AtomicLong> source) {
        Map<String, Long> copy = new HashMap<>();
        source.forEach((key, count) -> copy.put(key, count.get()));
        return Collections.unmodifiableMap(copy);
    }
}
