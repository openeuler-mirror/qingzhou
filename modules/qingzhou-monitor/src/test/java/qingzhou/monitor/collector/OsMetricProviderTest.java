package qingzhou.monitor.collector;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.common.OsMemory;
import qingzhou.monitor.api.Metric;

import java.util.HashSet;
import java.util.Set;
import java.util.TreeMap;

/**
 * OS 采集的稳定性契约：只出 MXBean 进程内可得的指标，同一序列不得重复出现
 * （重复系列会让渲染层丢掉整批 exposition），且不得再出现已按稳定性要求移除的指标
 * （磁盘 statvfs 会挂死、/proc 文件与 vm_stat 子进程跨平台不可靠）。
 */
public class OsMetricProviderTest {

    @Test
    public void collectMetrics_hasNoDuplicateOrNegativeSamples() {
        Set<Metric> metrics = new OsMetricProvider().collectMetrics();

        Assert.assertNotNull(metrics);
        Set<String> keys = new HashSet<>();
        boolean hasCpuCount = false;
        for (Metric metric : metrics) {
            // 序列标识 = 指标名 + 标签集：与渲染层的判重口径一致
            String key = metric.getName() + new TreeMap<>(metric.getLabels());
            Assert.assertTrue(keys.add(key), "duplicate series: " + key);
            Assert.assertTrue(metric.getValue() >= 0, "negative sample: " + key + "=" + metric.getValue());
            hasCpuCount |= "cpu_count".equals(metric.getName());
        }
        Assert.assertTrue(hasCpuCount, "cpu_count 来自 java.lang.management，任何平台都应有值");
    }

    @Test
    public void collectMetrics_omitsRemovedUnsafeMetrics() {
        Set<Metric> metrics = new OsMetricProvider().collectMetrics();

        for (Metric metric : metrics) {
            String name = metric.getName();
            Assert.assertFalse(name.startsWith("disk_"), "磁盘指标已移除（statvfs 挂死风险）: " + name);
            Assert.assertFalse(name.startsWith("network_"), "网络指标已移除（Linux 专属 /proc）: " + name);
            Assert.assertFalse("memory_available_bytes".equals(name), "可回收内存已移除（/proc、vm_stat 依赖）");
            Assert.assertFalse("memory_used_bytes".equals(name), "已用内存已移除（缺可用口径时会误导）");
        }
    }

    @Test
    public void collectMetrics_memoryTotalMatchesSharedReader() {
        long sharedTotal = OsMemory.totalBytes();
        for (Metric metric : new OsMetricProvider().collectMetrics()) {
            if ("memory_total_bytes".equals(metric.getName())) {
                Assert.assertEquals((long) metric.getValue(), sharedTotal, "内存总量须与共享读取点同源");
                return;
            }
        }
        // 共享读取点无值时两侧一致静默，不允许采集侧另起读取路径
        Assert.assertTrue(sharedTotal <= 0, "memory_total_bytes 缺失但共享总量=" + sharedTotal);
    }
}