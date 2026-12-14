package qingzhou.ai.chat.impl;

import java.util.*;

import org.osgi.service.component.annotations.Component;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;

/**
 * 会话侧健康度出口：样本全部取自进程级计数，与请求链路是否激活无关，故独立于 AiChat 单独注册。
 * 会话端点停用后序列仍在，运维可区分「归零」与「指标消失」。
 */
@Component(property = MetricProvider.PROVIDER_ID + "=ai_chat")
public class AiChatMetricProvider implements MetricProvider {

    @Override
    public Set<Metric> collectMetrics() {
        Set<Metric> metrics = new HashSet<>();
        metrics.add(Metric.of("streams_active", ChatMetrics.streamsActive(), Metric.Type.GAUGE));
        metrics.add(Metric.of("timeouts_total", ChatMetrics.hardTimeouts(), Metric.Type.COUNTER,
                Collections.singletonMap("kind", "hard")));
        metrics.add(Metric.of("timeouts_total", ChatMetrics.firstContentTimeouts(), Metric.Type.COUNTER,
                Collections.singletonMap("kind", "first_content")));
        metrics.add(Metric.of("client_disconnects_total", ChatMetrics.clientDisconnects(), Metric.Type.COUNTER));
        metrics.add(Metric.of("watchdog_tasks", ChatMetrics.watchdogsActive(), Metric.Type.GAUGE));
        return metrics;
    }
}
