package qingzhou.ai.skill.mcp.connector;

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;

/**
 * 远端技能健康度：会话重建与工具清单拉取失败都会让整个技能静默失效，只能靠计数发现。
 */
@Component(property = MetricProvider.PROVIDER_ID + "=ai_mcp_connector")
public class McpSkillMetricProvider implements MetricProvider {

    @Reference
    private McpSkillRegistry registry;

    @Override
    public Set<Metric> collectMetrics() {
        Set<Metric> metrics = new HashSet<>();
        metrics.add(Metric.of("servers_registered", registry.serverCount(), Metric.Type.GAUGE));
        metrics.add(Metric.of("tools_cached", registry.cachedToolCount(), Metric.Type.GAUGE));
        metrics.add(Metric.of("requests_total", McpSkillMetrics.requests(), Metric.Type.COUNTER));
        metrics.add(Metric.of("session_reconnects_total", McpSkillMetrics.reconnects(), Metric.Type.COUNTER));
        for (Map.Entry<String, AtomicLong> failure : McpSkillMetrics.failures().entrySet()) {
            metrics.add(Metric.of("failures_total", failure.getValue().get(), Metric.Type.COUNTER,
                    Collections.singletonMap("reason", failure.getKey())));
        }
        return metrics;
    }
}
