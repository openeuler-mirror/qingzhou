package qingzhou.ai.skill.registry;

import java.util.HashSet;
import java.util.Set;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;

/**
 * 技能包登记数：注册只在激活期追加、停用期清空，登记数只增不减即说明旧注册未被注销。
 */
@Component(property = MetricProvider.PROVIDER_ID + "=ai_skill")
public class SkillPackageMetricProvider implements MetricProvider {
    @Reference
    private SkillPackageLoader loader;

    @Override
    public Set<Metric> collectMetrics() {
        Set<Metric> metrics = new HashSet<>();
        metrics.add(Metric.of("packages", loader.packageCount(), Metric.Type.GAUGE,
                "Skill packages registered from the conf/skills directory"));
        return metrics;
    }
}
