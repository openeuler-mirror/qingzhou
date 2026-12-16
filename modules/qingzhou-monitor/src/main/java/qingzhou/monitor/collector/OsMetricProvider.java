package qingzhou.monitor.collector;

import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.util.HashSet;
import java.util.Set;

import org.osgi.service.component.annotations.Component;
import qingzhou.common.OsMemory;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;

/**
 * 操作系统层指标：CPU、物理内存与交换区、进程文件描述符。
 * 与 jvm 来源分开：这些值描述的是宿主机与进程所在的 OS，而不是 JVM 内部的堆、线程与 GC。
 * 两者的故障含义不同（堆占满与内存耗尽的处置完全不同），拆成独立 provider 后可以各自单独取值与告警。
 * <p>
 * 稳定性口径：只保留 MXBean 进程内调用即可取得的指标，全部为非阻塞、无子进程、无平台文件解析。
 * 以下指标已按稳定性要求移除，不要再加回来：
 * - 磁盘容量：对挂载点做 statvfs/isDirectory，网络盘（NFS/CIFS）挂死时是不可中断的本地调用，
 * 采集线程会永久卡住且随抓取次数累积；
 * - 网络流量、可回收内存（MemAvailable）：依赖 Linux 专属 /proc 文件，跨平台缺失且解析口径随内核变化；
 * - macOS 可回收内存：缓存过期即拉 vm_stat 子进程，高频抓取下有超时与开销风险，
 * 失败时已用内存会在两种口径间抖动。
 */
@Component(property = MetricProvider.PROVIDER_ID + "=os")
public class OsMetricProvider implements MetricProvider {
    private static final Metric.Type GAUGE = Metric.Type.GAUGE;
    private static final Metric.Type COUNTER = Metric.Type.COUNTER;

    @Override
    public Set<Metric> collectMetrics() {
        Set<Metric> metrics = new HashSet<>();

        OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
        metrics.add(Metric.of("cpu_count", os.getAvailableProcessors(), GAUGE));

        double loadAverage = os.getSystemLoadAverage();
        // 非 Unix 平台或不可用时返回负值，属缺失值而非"负载为负"，不输出样本
        if (loadAverage >= 0) {
            metrics.add(Metric.of("load_average_1m", loadAverage, GAUGE));
        }

        // 平台相关字段都在 com.sun 扩展里：JDK8 的 java.lang.management 接口没有这些方法。
        // 定制运行时可能没有装配该扩展，故按类型探测，而不是强转后直接用
        com.sun.management.OperatingSystemMXBean ext = os instanceof com.sun.management.OperatingSystemMXBean
                ? (com.sun.management.OperatingSystemMXBean) os : null;
        if (ext != null) {
            collectCpu(metrics, ext);
        }

        // 内存与交换区经全库唯一读取点取值，不可用时快照为 -1，由成组校验自然跳过
        collectMemory(metrics, OsMemory.read());

        collectFileDescriptors(metrics, os);
        return metrics;
    }

    // getSystemCpuLoad/getProcessCpuLoad 在 JDK14 起被 getCpuLoad 取代，但本模块按 JDK8 编译，只能用旧名；
    // 两者语义一致（[0,1] 区间，不可用为负），后续提升编译级别时再换
    @SuppressWarnings("deprecation")
    private static void collectCpu(Set<Metric> metrics, com.sun.management.OperatingSystemMXBean ext) {
        double system = ext.getSystemCpuLoad();
        // 首次采样无历史值可比，JDK 直接返回 0：这是采样口径而非"CPU 空闲"，量级无意义的 0 照原样上报，不做过滤
        if (system >= 0) {
            metrics.add(Metric.of("cpu_usage_percent", system * 100d, GAUGE));
        }

        double process = ext.getProcessCpuLoad();
        if (process >= 0) {
            metrics.add(Metric.of("process_cpu_usage_percent", process * 100d, GAUGE));
        }

        long cpuNanos = ext.getProcessCpuTime();
        // 进程累计 CPU 时间自增且不随采样间隔重置，按 counter 上报才能用 rate() 求占用趋势
        if (cpuNanos >= 0) {
            metrics.add(Metric.of("process_cpu_seconds_total", cpuNanos / 1e9d, COUNTER));
        }
    }

    private static void collectMemory(Set<Metric> metrics, OsMemory.Snapshot memory) {
        // 取不到容量时 free 也没有意义，整组跳过，避免出现"总容量 0、空闲 -1"这类自相矛盾的样本。
        // 只报总量与空闲，不再输出 used/available：可信的"可用"口径依赖 /proc/meminfo 或 vm_stat（已移除），
        // 而"总量 - 空闲"会把可回收页缓存算成已用，让一台健康的机器恒显示内存将满，宁缺勿滥
        if (memory.totalBytes > 0 && memory.freeBytes >= 0) {
            metrics.add(Metric.of("memory_total_bytes", memory.totalBytes, GAUGE));
            metrics.add(Metric.of("memory_free_bytes", memory.freeBytes, GAUGE));
        }

        // 交换区没有缓存可回收，空闲即可用，三项同出
        if (memory.swapTotalBytes > 0 && memory.swapFreeBytes >= 0) {
            metrics.add(Metric.of("swap_total_bytes", memory.swapTotalBytes, GAUGE));
            metrics.add(Metric.of("swap_free_bytes", memory.swapFreeBytes, GAUGE));
            metrics.add(Metric.of("swap_used_bytes", memory.swapTotalBytes - memory.swapFreeBytes, GAUGE));
        }
    }

    private static void collectFileDescriptors(Set<Metric> metrics, OperatingSystemMXBean os) {
        // 描述符上限是进程级的硬约束，用尽后表现为随机 "Too many open files"，所以单独成对上报
        if (!(os instanceof com.sun.management.UnixOperatingSystemMXBean)) return;
        com.sun.management.UnixOperatingSystemMXBean unix = (com.sun.management.UnixOperatingSystemMXBean) os;

        long open = unix.getOpenFileDescriptorCount();
        if (open >= 0) {
            metrics.add(Metric.of("process_open_fds", open, GAUGE));
        }
        long max = unix.getMaxFileDescriptorCount();
        if (max > 0) {
            metrics.add(Metric.of("process_max_fds", max, GAUGE));
        }
    }
}