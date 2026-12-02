package qingzhou.agent;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * agent 侧运行期口径的唯一写入口：报文被拒、重注册与密钥重建都是「本该稳定却随时间劣化」的信号，
 * 各端点与后台线程分散写入，故收敛到 bundle 级单例。
 */
final class AgentMetrics {
    private static final Map<String, AtomicLong> ENVELOPE_ERRORS = new ConcurrentHashMap<>();
    private static final AtomicLong REREGISTRATIONS = new AtomicLong();
    private static final AtomicLong CENTER_SWITCHES = new AtomicLong();
    private static final AtomicLong CIPHER_REBUILDS = new AtomicLong();
    private static final AtomicLong INVOKES = new AtomicLong();
    private static final AtomicLong INVOKE_FAILURES = new AtomicLong();
    private static final AtomicLong UPLOAD_RELEASES = new AtomicLong();
    private static final AtomicLong UPLOAD_EXPIRED = new AtomicLong();

    private AgentMetrics() {
    }

    static void envelopeError(String kind) {
        ENVELOPE_ERRORS.computeIfAbsent(kind, key -> new AtomicLong()).incrementAndGet();
    }

    static void reregistration() {
        REREGISTRATIONS.incrementAndGet();
    }

    static void centerSwitch() {
        CENTER_SWITCHES.incrementAndGet();
    }

    static void cipherRebuild() {
        CIPHER_REBUILDS.incrementAndGet();
    }

    static void invoke(boolean success) {
        INVOKES.incrementAndGet();
        if (!success) INVOKE_FAILURES.incrementAndGet();
    }

    static void uploadReleased() {
        UPLOAD_RELEASES.incrementAndGet();
    }

    static void uploadExpired() {
        UPLOAD_EXPIRED.incrementAndGet();
    }

    static Map<String, Long> envelopeErrors() {
        Map<String, Long> copy = new HashMap<>();
        AgentMetrics.ENVELOPE_ERRORS.forEach((key, count) -> copy.put(key, count.get()));
        return Collections.unmodifiableMap(copy);
    }

    static long reregistrations() {
        return REREGISTRATIONS.get();
    }

    static long centerSwitches() {
        return CENTER_SWITCHES.get();
    }

    static long cipherRebuilds() {
        return CIPHER_REBUILDS.get();
    }

    static long invokes() {
        return INVOKES.get();
    }

    static long invokeFailures() {
        return INVOKE_FAILURES.get();
    }

    static long uploadReleases() {
        return UPLOAD_RELEASES.get();
    }

    static long expiredUploads() {
        return UPLOAD_EXPIRED.get();
    }
}
