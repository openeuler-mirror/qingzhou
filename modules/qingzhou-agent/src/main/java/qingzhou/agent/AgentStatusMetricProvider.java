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
 * 通道健康与请求口径：注册抖动、主备切换与报文被拒是实例「在线但不可用」的早期证据，
 * 其中重注册与切换次数只增不减，单看注册态无法区分稳定与反复抖动。
 */
@Component(property = MetricProvider.PROVIDER_ID + "=agent")
public class AgentStatusMetricProvider implements MetricProvider {
    private static final String ENVELOPE_DESC = "Agent endpoint requests rejected before or after decryption, by kind";

    @Reference
    private Heartbeat heartbeat;

    @Override
    public Set<Metric> collectMetrics() {
        Set<Metric> metrics = new HashSet<>();
        metrics.add(Metric.of("centers", heartbeat.centers(), Metric.Type.GAUGE,
                "Registry centers configured for this agent"));
        metrics.add(Metric.of("reregistrations_total", AgentMetrics.reregistrations(), Metric.Type.COUNTER,
                "Full registrations triggered because the local instance fingerprint changed"));
        metrics.add(Metric.of("center_switches_total", AgentMetrics.centerSwitches(), Metric.Type.COUNTER,
                "Heartbeat center switches between configured registry centers"));
        metrics.add(Metric.of("cipher_rebuilds_total", AgentMetrics.cipherRebuilds(), Metric.Type.COUNTER,
                "Per-instance ciphers rebuilt because the instance secret changed"));
        metrics.add(Metric.of("invoke_total", AgentMetrics.invokes(), Metric.Type.COUNTER,
                "Invoke requests handled by this agent"));
        metrics.add(Metric.of("invoke_failures_total", AgentMetrics.invokeFailures(), Metric.Type.COUNTER,
                "Invoke requests that failed inside the application"));
        for (Map.Entry<String, Long> error : AgentMetrics.envelopeErrors().entrySet()) {
            metrics.add(Metric.of("envelope_errors_total", error.getValue(), Metric.Type.COUNTER,
                    Collections.singletonMap("kind", error.getKey()), ENVELOPE_DESC));
        }
        return metrics;
    }
}
