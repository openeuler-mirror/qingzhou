package qingzhou.store.impl;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import org.osgi.service.component.annotations.Component;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;

/**
 * 存储规模出口：键数只增不减是内存存储打满堆、文件存储打满磁盘的前置信号，
 * 残留临时文件数则单独暴露崩溃后的清理缺口。
 */
@Component(property = MetricProvider.PROVIDER_ID + "=store")
public class StoreMetricProvider implements MetricProvider {
    private static final String ENTRIES_DESC = "Keys currently held by the store, by backend";
    private static final String INSTANCES_DESC = "Store instances created in this process, by backend";

    @Override
    public Set<Metric> collectMetrics() {
        StoreMetrics.FileUsage fileUsage = StoreMetrics.fileUsage();
        Set<Metric> metrics = new HashSet<>();

        metrics.add(Metric.of("entries", StoreMetrics.memoryEntries(), Metric.Type.GAUGE,
                Collections.singletonMap("kind", "memory"), ENTRIES_DESC));
        metrics.add(Metric.of("entries", fileUsage.keys, Metric.Type.GAUGE,
                Collections.singletonMap("kind", "file"), ENTRIES_DESC));
        metrics.add(Metric.of("instances", StoreMetrics.fileStores(), Metric.Type.GAUGE,
                Collections.singletonMap("kind", "file"), INSTANCES_DESC));
        metrics.add(Metric.of("temp_files", fileUsage.tempFiles, Metric.Type.GAUGE,
                "Files left behind by interrupted atomic writes on file stores"));
        metrics.add(Metric.of("scan_failures_total", StoreMetrics.scanFailures(), Metric.Type.COUNTER,
                "File store directories that could not be listed for this scrape"));
        return metrics;
    }
}
