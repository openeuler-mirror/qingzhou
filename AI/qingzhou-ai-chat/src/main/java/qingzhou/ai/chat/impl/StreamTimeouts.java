package qingzhou.ai.chat.impl;

import java.util.Map;

import qingzhou.common.Configs;

/**
 * SSE 流生命周期阈值：心跳间隔、首字超时与会话总时长硬上限。
 * 硬上限须大于首字超时，否则首字判定永远先于总时长兜底，两项配置相互抵消
 */
final class StreamTimeouts {
    final long heartbeatIntervalMs;
    final long firstContentTimeoutMs;
    final long hardTimeoutMs;

    StreamTimeouts(Map<String, String> config) {
        Configs configs = new Configs(config);
        heartbeatIntervalMs = configs.atLeast("heartbeat_interval_seconds", 1, 10) * 1000L;
        firstContentTimeoutMs = configs.atLeast("first_content_timeout_seconds", 1, 600) * 1000L;
        hardTimeoutMs = configs.atLeast("stream_timeout_seconds", 1, 1800) * 1000L;
        if (hardTimeoutMs <= firstContentTimeoutMs) {
            throw new IllegalArgumentException("stream_timeout_seconds must be greater than "
                    + "first_content_timeout_seconds, got: " + hardTimeoutMs / 1000 + "/" + firstContentTimeoutMs / 1000);
        }
    }
}
