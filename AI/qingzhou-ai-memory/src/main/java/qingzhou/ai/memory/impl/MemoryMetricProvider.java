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
        metrics.add(Metric.of("conversations_active", catalog.activeCount(), Metric.Type.GAUGE,
                "Active conversations tracked by the index"));
        metrics.add(Metric.of("conversations_archived", catalog.archivedCount(), Metric.Type.GAUGE,
                "Archived conversations tracked by the index"));
        metrics.add(Metric.of("conversation_users", catalog.activeUsers(), Metric.Type.GAUGE,
                "Users currently owning active conversations"));
        metrics.add(Metric.of("store_bytes", catalog.totalBytes(), Metric.Type.GAUGE,
                "Total bytes of the conversation records"));
        metrics.add(Metric.of("persist_failures_total", store.persistFailures(), Metric.Type.COUNTER,
                "Maintenance writes rejected by the conversation store"));
        metrics.add(Metric.of("parse_failures_total", store.parseFailures(), Metric.Type.COUNTER,
                "Conversation records skipped because they could not be parsed"));
        metrics.add(Metric.of("compaction_queue", compactor.queueSize(), Metric.Type.GAUGE,
                "Compaction tasks waiting behind the single compactor thread"));
        metrics.add(Metric.of("compaction_pending", compactor.pendingCount(), Metric.Type.GAUGE,
                "Conversations currently marked as waiting for compaction"));
        metrics.add(Metric.of("compaction_dropped_total", compactor.droppedCount(), Metric.Type.COUNTER,
                "Compaction tasks dropped because the queue was full"));
        metrics.add(Metric.of("hard_truncations_total", MemoryMetrics.hardTruncations(), Metric.Type.COUNTER,
                "Conversations truncated to the hard message limit because compaction lagged"));
        metrics.add(Metric.of("quota_archived_total", MemoryMetrics.archivedCount(), Metric.Type.COUNTER,
                "Conversations archived to converge the memory quota"));
        metrics.add(Metric.of("quota_deleted_total", MemoryMetrics.deletedCount(), Metric.Type.COUNTER,
                "Conversations deleted to converge the memory quota"));
        return metrics;
    }
}
