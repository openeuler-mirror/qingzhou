package qingzhou.ai.agent.impl;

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
 * 任务表与执行池水位：任务表只按条数淘汰、worker 有线，两者逼近上限即受理开始被拒。
 */
@Component(property = MetricProvider.PROVIDER_ID + "=ai_agent")
public class AgentTaskMetricProvider implements MetricProvider {
    private static final String FAILURES_DESC = "Agent tasks that ended without a result, by reason";

    @Reference
    private AgentServiceImpl agentService;

    @Override
    public Set<Metric> collectMetrics() {
        Set<Metric> metrics = new HashSet<>();
        metrics.add(Metric.of("tasks_tracked", agentService.tasksTracked(), Metric.Type.GAUGE,
                "Agent tasks retained in memory, newest kept up to the capacity"));
        metrics.add(Metric.of("worker_active", agentService.workerActive(), Metric.Type.GAUGE,
                "Worker threads currently running an agent task"));
        metrics.add(Metric.of("worker_queue_size", agentService.workerQueueSize(), Metric.Type.GAUGE,
                "Agent tasks waiting in the worker queue"));
        metrics.add(Metric.of("worker_completed_total", agentService.workerCompleted(), Metric.Type.COUNTER,
                "Agent tasks completed by the worker pool"));
        metrics.add(Metric.of("tasks_submitted_total", AgentTaskMetrics.submittedCount(), Metric.Type.COUNTER,
                "Agent tasks accepted from callers"));
        metrics.add(Metric.of("tasks_succeeded_total", AgentTaskMetrics.succeededCount(), Metric.Type.COUNTER,
                "Agent tasks that ended with a result"));
        metrics.add(Metric.of("tasks_cancelled_total", AgentTaskMetrics.cancelledCount(), Metric.Type.COUNTER,
                "Agent tasks cancelled while still running"));
        for (Map.Entry<String, AtomicLong> failure : AgentTaskMetrics.failures().entrySet()) {
            metrics.add(Metric.of("task_failures_total", failure.getValue().get(), Metric.Type.COUNTER,
                    Collections.singletonMap("reason", failure.getKey()), FAILURES_DESC));
        }
        return metrics;
    }
}
