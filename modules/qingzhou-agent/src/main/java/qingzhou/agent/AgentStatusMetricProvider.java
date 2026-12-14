package qingzhou.agent;

import java.util.*;

import org.osgi.service.component.annotations.Component;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;

/**
 * 进程级计数出口：注册抖动、报文被拒与上传配额回收都只随时间单向前进，
 * 与各端点组件的激活状态无关，故集中在此，不随任一业务组件停用而消失。
 */
@Component(property = MetricProvider.PROVIDER_ID + "=" + AgentMetrics.METRIC_PROVIDER_ID)
public class AgentStatusMetricProvider implements MetricProvider {

    @Override
    public Set<Metric> collectMetrics() {
        Set<Metric> metrics = new HashSet<>();
        metrics.add(Metric.of("reregistrations_total", AgentMetrics.reregistrations(), Metric.Type.COUNTER));
        metrics.add(Metric.of("cipher_rebuilds_total", AgentMetrics.cipherRebuilds(), Metric.Type.COUNTER));
        metrics.add(Metric.of("invoke_total", AgentMetrics.invokes(), Metric.Type.COUNTER));
        metrics.add(Metric.of("invoke_failures_total", AgentMetrics.invokeFailures(), Metric.Type.COUNTER));
        metrics.add(Metric.of("upload_released_total", AgentMetrics.uploadReleases(), Metric.Type.COUNTER));
        metrics.add(Metric.of("upload_expired_cleaned_total", AgentMetrics.expiredUploads(), Metric.Type.COUNTER));
        for (Map.Entry<String, Long> error : AgentMetrics.envelopeErrors().entrySet()) {
            metrics.add(Metric.of("envelope_errors_total", error.getValue(), Metric.Type.COUNTER,
                    Collections.singletonMap("kind", error.getKey())));
        }
        return metrics;
    }
}
