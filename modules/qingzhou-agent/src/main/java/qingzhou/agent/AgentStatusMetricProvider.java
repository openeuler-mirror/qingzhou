package qingzhou.agent;

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;

/**
 * 通道健康与请求口径：注册抖动与报文被拒是实例「在线但不可用」的早期证据，
 * 其中重注册次数只增不减，单看注册态无法区分稳定与反复抖动。
 */
@Component(property = MetricProvider.PROVIDER_ID + "=agent")
public class AgentStatusMetricProvider implements MetricProvider {

    @Reference
    private Heartbeat heartbeat;

    @Override
    public Set<Metric> collectMetrics() {
        Set<Metric> metrics = new HashSet<>();
        metrics.add(Metric.of("centers", heartbeat.centers(), Metric.Type.GAUGE));
        metrics.add(Metric.of("reregistrations_total", AgentMetrics.reregistrations(), Metric.Type.COUNTER));
        metrics.add(Metric.of("cipher_rebuilds_total", AgentMetrics.cipherRebuilds(), Metric.Type.COUNTER));
        metrics.add(Metric.of("invoke_total", AgentMetrics.invokes(), Metric.Type.COUNTER));
        metrics.add(Metric.of("invoke_failures_total", AgentMetrics.invokeFailures(), Metric.Type.COUNTER));
        for (Map.Entry<String, Long> error : AgentMetrics.envelopeErrors().entrySet()) {
            metrics.add(Metric.of("envelope_errors_total", error.getValue(), Metric.Type.COUNTER,
                    Collections.singletonMap("kind", error.getKey())));
        }
        return metrics;
    }
}
