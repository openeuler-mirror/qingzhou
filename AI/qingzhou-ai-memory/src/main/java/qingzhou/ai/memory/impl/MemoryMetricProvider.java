package qingzhou.ai.memory.impl;

import java.util.HashSet;
import java.util.Set;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;

/**
 * 记忆占用：读派生索引的只读快照，抓取不进入会话读写的同步块。
 */
@Component(property = MetricProvider.PROVIDER_ID + "=ai_memory")
public class MemoryMetricProvider implements MetricProvider {
    @Reference
    private ConversationStoreImpl store;

    @Override
    public Set<Metric> collectMetrics() {
        ConversationCatalog catalog = store.catalog();
        ConversationCompactor compactor = store.compactor();
        Set<Metric> metrics = new HashSet<>();
        metrics.add(Metric.of("conversations_active", catalog.activeCount(), Metric.Type.GAUGE));
        metrics.add(Metric.of("conversations_archived", catalog.archivedCount(), Metric.Type.GAUGE));
        metrics.add(Metric.of("conversation_users", catalog.activeUsers(), Metric.Type.GAUGE));
        metrics.add(Metric.of("store_bytes", catalog.totalBytes(), Metric.Type.GAUGE));
        metrics.add(Metric.of("persist_failures_total", store.persistFailures(), Metric.Type.COUNTER));
        metrics.add(Metric.of("parse_failures_total", store.parseFailures(), Metric.Type.COUNTER));
        metrics.add(Metric.of("compaction_queue", compactor.queueSize(), Metric.Type.GAUGE));
        metrics.add(Metric.of("compaction_pending", compactor.pendingCount(), Metric.Type.GAUGE));
        metrics.add(Metric.of("compaction_dropped_total", compactor.droppedCount(), Metric.Type.COUNTER));
        metrics.add(Metric.of("hard_truncations_total", MemoryMetrics.hardTruncations(), Metric.Type.COUNTER));
        metrics.add(Metric.of("quota_archived_total", MemoryMetrics.archivedCount(), Metric.Type.COUNTER));
        metrics.add(Metric.of("quota_deleted_total", MemoryMetrics.deletedCount(), Metric.Type.COUNTER));
        return metrics;
    }
}
