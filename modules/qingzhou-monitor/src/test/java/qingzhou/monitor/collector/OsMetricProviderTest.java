package qingzhou.monitor.collector;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.monitor.api.Metric;

import java.util.*;

/**
 * OS 采集的三类硬约束：各平台数据源的解析口径（/proc/net/dev、/proc/mounts、/proc/meminfo、vm_stat）、
 * 同一序列不得重复出现（重复系列会让渲染层丢掉整批 exposition）、
 * 以及容量不可信时宁缺勿滥（没有 statvfs 实现的文件系统会返回 Long.MAX_VALUE 这类哨兵值）。
 */
public class OsMetricProviderTest {

    @Test
    public void parseProcNetDev_skipsHeaderAndTakesRxTxBytes() {
        List<String> lines = Arrays.asList(
                "Inter-|   Receive                                                |  Transmit",
                " face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed",
                "    lo: 1234 10 0 0 0 0 0 0 5678 20 0 0 0 0 0 0",
                "  eth0: 900000 1 2 3 4 5 6 7 8000 9 10 11 12 13 14 15");

        Map<String, long[]> counters = OsMetricProvider.parseProcNetDev(lines);

        Assert.assertEquals(counters.size(), 2, "表头不应被当成接口");
        Assert.assertEquals(counters.get("lo"), new long[]{1234L, 5678L});
        Assert.assertEquals(counters.get("eth0"), new long[]{900000L, 8000L});
    }

    @Test
    public void parseProcNetDev_skipsMalformedLines() {
        List<String> lines = Arrays.asList(
                "  eth0: 12 34 0",                                  // 列数不足 16
                "  broken: abc 1 2 3 4 5 6 7 8 9 10 11 12 13 14",   // 收到非数字
                "  : 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16",      // 接口名为空
                "  eth1: 5 0 0 0 0 0 0 0 6 0 0 0 0 0 0 0");

        Map<String, long[]> counters = OsMetricProvider.parseProcNetDev(lines);

        Assert.assertEquals(counters.size(), 1, "只有格式完整的行可以被采纳");
        Assert.assertEquals(counters.get("eth1"), new long[]{5L, 6L});
    }

    @Test
    public void parseProcMounts_unescapesPathsAndSkipsPseudoFileSystems() {
        List<String> lines = Arrays.asList(
                "/dev/sda1 / xfs rw,seclabel,relatime 0 0",
                "tmpfs /dev/shm tmpfs rw,nosuid,nodev 0 0",
                "proc /proc proc rw,relatime 0 0",
                "/dev/sdb1 /data/my\\040disk ext4 rw 0 0",
                "garbage-line",
                "/dev/sdc1 /mnt/nfs nfs4 rw,addr=10.0.0.1 0 0");

        List<String[]> mounts = OsMetricProvider.parseProcMounts(lines);

        Assert.assertEquals(mounts.size(), 4, "proc 伪文件系统与残缺行都不应成为磁盘");
        Assert.assertEquals(mounts.get(0), new String[]{"/dev/sda1", "/", "xfs"});
        // tmpfs 是真实可写容量，保留；\040 需还原为空格，否则标签值里是八进制原文
        Assert.assertEquals(mounts.get(1), new String[]{"tmpfs", "/dev/shm", "tmpfs"});
        Assert.assertEquals(mounts.get(2), new String[]{"/dev/sdb1", "/data/my disk", "ext4"});
        // 网络文件系统同样是可写容量，容量告警对它有实际意义
        Assert.assertEquals(mounts.get(3), new String[]{"/dev/sdc1", "/mnt/nfs", "nfs4"});
    }

    @Test
    public void parseMemAvailable_convertsKiloBytesAndToleratesMissingField() {
        List<String> lines = Arrays.asList(
                "MemTotal:       16316384 kB",
                "MemFree:          130000 kB",
                "MemAvailable:    8192000 kB",
                "SwapTotal:       8388608 kB");

        Assert.assertEquals(OsMetricProvider.parseMemAvailable(lines), 8192000L * 1024L);
        // 老内核没有 MemAvailable：返回 -1，由调用方退回 MemFree
        Assert.assertEquals(OsMetricProvider.parseMemAvailable(Collections.singletonList("MemTotal: 1 kB")), -1L);
        Assert.assertEquals(OsMetricProvider.parseMemAvailable(Collections.singletonList("MemAvailable:")), -1L);
    }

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
    public void apfsContainer_mergesVolumesOfSameContainer() {
        // 同一容器的四个卷必须归并成一个标识，否则 494 GB 的盘会被报成四块
        Assert.assertEquals(OsMetricProvider.apfsContainer("/dev/disk3s2"), "/dev/disk3");
        Assert.assertEquals(OsMetricProvider.apfsContainer("/dev/disk3s5"), "/dev/disk3");
        Assert.assertEquals(OsMetricProvider.apfsContainer("/dev/disk12s3"), "/dev/disk12");
        // 其它平台的设备名不能被误伤
        Assert.assertEquals(OsMetricProvider.apfsContainer("/dev/sda1"), "/dev/sda1");
        Assert.assertEquals(OsMetricProvider.apfsContainer("C:\\"), "C:\\");
        Assert.assertEquals(OsMetricProvider.apfsContainer("overlay"), "overlay");
        Assert.assertEquals(OsMetricProvider.apfsContainer("tmpfs"), "tmpfs");
    }

    @Test
    public void isPlausibleCapacity_rejectsSentinelAndInvertedValues() {
        // hpvs_fs 的 statvfs 返回 Long.MAX_VALUE：不是容量，必须当缺失处理
        Assert.assertFalse(OsMetricProvider.isPlausibleCapacity(Long.MAX_VALUE, Long.MAX_VALUE));
        Assert.assertFalse(OsMetricProvider.isPlausibleCapacity(0L, 0L), "空设备不出样本");
        Assert.assertFalse(OsMetricProvider.isPlausibleCapacity(1000L, -1L), "取不到可用空间不出样本");
        Assert.assertFalse(OsMetricProvider.isPlausibleCapacity(1000L, 2000L), "可用大于总量说明口径不一致");
        Assert.assertTrue(OsMetricProvider.isPlausibleCapacity(494384795648L, 11459563520L));
    }

    @Test
    public void parseVmStat_computesReclaimableBytes() {
        List<String> lines = Arrays.asList(
                "Mach Virtual Memory Statistics: (page size of 16384 bytes)",
                "Pages free:                                4177.",
                "Pages active:                            228595.",
                "Pages inactive:                          228033.",
                "Pages speculative:                          237.",
                "Pages wired down:                        160834.",
                "Pages purgeable:                            850.");

        long available = OsMetricProvider.parseVmStat(lines);

        // free + inactive + speculative + purgeable，active 与 wired 不可回收，不计入
        Assert.assertEquals(available, (4177L + 228033L + 237L + 850L) * 16384L);
        // 缺页大小或缺任一计数：返回 -1，由调用方退回 MemFree
        Assert.assertEquals(OsMetricProvider.parseVmStat(Collections.singletonList("Pages free: 1.")), -1L);
        Assert.assertEquals(OsMetricProvider.parseVmStat(Collections.<String>emptyList()), -1L);
    }
}
