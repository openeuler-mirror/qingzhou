package qingzhou.common;

import java.io.BufferedReader;
import java.io.FileReader;
import java.lang.management.ManagementFactory;

/**
 * OS 物理内存与交换区的全库唯一读取点：探测 HotSpot 扩展接口并读取容量值。
 * 物理内存总量在扩展接口不可用时于 Linux 退读 /proc/meminfo，仍不可用统一为 -1；
 * 缺失值的上报策略（如注册侧上报 0、监控侧跳过样本）留在各调用模块。
 */
public final class OsMemory {
    // MXBean 是进程内单例，扩展接口有无在运行期不变，类加载时探测一次即可；
    // 必须用类字面量引用 com.sun.management（而非 Class.forName），OSGi 打包才能自动 Import 该包
    private static final com.sun.management.OperatingSystemMXBean EXT = probe();
    // 物理内存总量在进程生命周期内不变，读一次缓存；空闲量是动态量，每次现读
    private static final long TOTAL_BYTES = readTotalBytes();

    private OsMemory() {
    }

    /**
     * 物理内存总量（字节）：扩展接口不可用时 Linux 下退读 /proc/meminfo，仍不可用为 -1；首次读取后缓存。
     */
    public static long totalBytes() {
        return TOTAL_BYTES;
    }

    /**
     * 当前内存与交换区快照：总量取缓存，空闲量每次现读。
     * 交换区可在运行期启停（swapon/swapoff），其总量与空闲均现读。
     */
    @SuppressWarnings("deprecation")
    public static Snapshot read() {
        if (EXT == null) {
            return new Snapshot(TOTAL_BYTES, -1, -1, -1);
        }
        return new Snapshot(TOTAL_BYTES, EXT.getFreePhysicalMemorySize(),
                EXT.getTotalSwapSpaceSize(), EXT.getFreeSwapSpaceSize());
    }

    private static com.sun.management.OperatingSystemMXBean probe() {
        // 平台相关字段都在 com.sun 扩展里：JDK8 的 java.lang.management 接口没有这些方法；
        // 定制运行时可能没有装配该扩展，故按类型探测，而不是强转后直接用
        java.lang.management.OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
        return os instanceof com.sun.management.OperatingSystemMXBean
                ? (com.sun.management.OperatingSystemMXBean) os : null;
    }

    // getTotalPhysicalMemorySize 自 JDK14 起废弃但保留为默认方法（委托 getTotalMemorySize），
    // JDK8 至新版运行时均在；新名在 JDK8 编译期不存在，故直调旧名
    @SuppressWarnings("deprecation")
    private static long readTotalBytes() {
        if (EXT != null) {
            return EXT.getTotalPhysicalMemorySize();
        }
        // 平台兜底：Linux 下退读 /proc/meminfo 的 MemTotal
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/meminfo"))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("MemTotal:")) {
                    String[] parts = line.trim().split("\\s+");
                    if (parts.length >= 2) {
                        return Long.parseLong(parts[1]) * 1024L; // /proc/meminfo 单位为 kB，转成字节
                    }
                }
            }
        } catch (Exception ignored) {
            // 非 Linux 或读取失败
        }
        return -1;
    }

    /**
     * 一次读取的结果（字节），-1 表示不可用；仅由 read() 构造，不可变。
     */
    public static final class Snapshot {
        public final long totalBytes;
        public final long freeBytes;
        public final long swapTotalBytes;
        public final long swapFreeBytes;

        private Snapshot(long totalBytes, long freeBytes, long swapTotalBytes, long swapFreeBytes) {
            this.totalBytes = totalBytes;
            this.freeBytes = freeBytes;
            this.swapTotalBytes = swapTotalBytes;
            this.swapFreeBytes = swapFreeBytes;
        }
    }
}