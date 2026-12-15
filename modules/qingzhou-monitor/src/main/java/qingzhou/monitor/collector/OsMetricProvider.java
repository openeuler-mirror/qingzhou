package qingzhou.monitor.collector;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.osgi.service.component.annotations.Component;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;

/**
 * 操作系统层指标：CPU、物理内存与交换区、磁盘容量、网络流量、进程文件描述符。
 * 与 jvm 来源分开：这些值描述的是宿主机与进程所在的 OS，而不是 JVM 内部的堆、线程与 GC。
 * 两者的故障含义不同（磁盘写满与堆占满的处置完全不同），拆成独立 provider 后可以各自单独取值与告警。
 */
@Component(property = MetricProvider.PROVIDER_ID + "=os")
public class OsMetricProvider implements MetricProvider {
    private static final Metric.Type GAUGE = Metric.Type.GAUGE;
    private static final Metric.Type COUNTER = Metric.Type.COUNTER;

    // 伪文件系统没有独立存储容量：把它们当磁盘上报只会制造恒定满/恒定空的噪声，并抬高序列基数。
    // devfs/nullfs 是 macOS 的合成挂载（每个 .app 一个 nullfs），同样不是真实存储
    private static final Set<String> PSEUDO_FS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "proc", "sysfs", "devtmpfs", "devpts", "cgroup", "cgroup2", "securityfs", "debugfs", "tracefs",
            "pstore", "bpf", "configfs", "fusectl", "mqueue", "hugetlbfs", "autofs", "binfmt_misc", "nsfs",
            "rpc_pipefs", "selinuxfs", "efivarfs", "devfs", "nullfs")));

    // Linux 的挂载表与各类计数器：其它平台没有等价文件，相应指标整体缺失，其余指标照常上报
    private static final Path PROC_MOUNTS = Paths.get("/proc/mounts");
    private static final Path PROC_NET_DEV = Paths.get("/proc/net/dev");
    // 内存"可用"的口径：MemFree 不含可回收页缓存，拿它算使用率会恒显示接近 100%
    private static final Path PROC_MEMINFO = Paths.get("/proc/meminfo");

    // 文件系统对 statvfs 无实现时（hpvs_fs、部分网络盘）会返回 Long.MAX_VALUE 这类哨兵值，
    // 换算出来是 8 EiB，直接进看板会把容量聚合与使用率彻底带偏；1 PiB 之上当作"取不到容量"
    private static final long MAX_PLAUSIBLE_CAPACITY = 1L << 50;

    // APFS 的每个卷共享同一个容器的空间池，FileStore 给的是容器级容量：
    // 不把 disk3s2/s4/s5/s6 归并成 disk3，同一块盘会被当成四块盘各报一遍
    private static final Pattern APFS_VOLUME = Pattern.compile("^(/dev/disk\\d+)s\\d+$");

    // 容器里 /proc/keys、/proc/timer_list 这类 tmpfs 挂载点没有磁盘含义
    private static final String[] PSEUDO_MOUNT_PREFIXES = {"/proc/", "/sys/"};

    // macOS 取可回收内存要读 vm_stat（进程调用），按 5 秒缓存摊掉开销；失败也缓存，避免每次抓取都拉子进程
    private static final long MAC_MEMORY_TTL_MILLIS = 5000L;
    private static volatile long macAvailableCache = -1;
    private static volatile long macAvailableAt = 0L;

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
            collectMemory(metrics, ext);
        }

        collectDisk(metrics);
        collectNetwork(metrics);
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

    @SuppressWarnings("deprecation")
    private static void collectMemory(Set<Metric> metrics, com.sun.management.OperatingSystemMXBean ext) {
        long total = ext.getTotalPhysicalMemorySize();
        long free = ext.getFreePhysicalMemorySize();
        // 取不到容量时 free 也没有意义，整组跳过，避免出现"总容量 0、已用 -1"这类自相矛盾的样本
        if (total > 0 && free >= 0) {
            metrics.add(Metric.of("memory_total_bytes", total, GAUGE));
            metrics.add(Metric.of("memory_free_bytes", free, GAUGE));

            // 已用按"总量 - 可用"算：MemFree 不含可回收页缓存，拿它当已用会让一台健康的机器恒显示内存将满
            long available = availableMemory();
            boolean hasAvailable = available >= 0 && available <= total;
            if (hasAvailable) {
                metrics.add(Metric.of("memory_available_bytes", available, GAUGE));
            }
            metrics.add(Metric.of("memory_used_bytes", total - (hasAvailable ? available : free), GAUGE));
        }

        // 交换区没有缓存可回收，空闲即可用，三项同出
        long swapTotal = ext.getTotalSwapSpaceSize();
        long swapFree = ext.getFreeSwapSpaceSize();
        if (swapTotal > 0 && swapFree >= 0) {
            metrics.add(Metric.of("swap_total_bytes", swapTotal, GAUGE));
            metrics.add(Metric.of("swap_free_bytes", swapFree, GAUGE));
            metrics.add(Metric.of("swap_used_bytes", swapTotal - swapFree, GAUGE));
        }
    }

    /**
     * 可回收内存：Linux 读 /proc/meminfo 的 MemAvailable，macOS 读 vm_stat 的可回收页。
     * 两者都取不到时返回 -1，由调用方退回 MemFree。
     */
    private static long availableMemory() {
        long linux = memAvailable();
        if (linux >= 0) return linux;
        return macAvailable();
    }

    /**
     * /proc/meminfo 的 MemAvailable（Linux 3.14+）：把可回收的页缓存与可回收 slab 计入可用，
     * 与 top/free 的 available 列同口径。取不到时返回 -1，由调用方退回 MemFree。
     */
    private static long memAvailable() {
        if (!Files.isReadable(PROC_MEMINFO)) return -1;
        try {
            return parseMemAvailable(Files.readAllLines(PROC_MEMINFO, StandardCharsets.US_ASCII));
        } catch (IOException e) {
            return -1;
        }
    }

    static long parseMemAvailable(List<String> lines) {
        for (String line : lines) {
            // 形如 "MemAvailable:   12345678 kB"，单位固定 kB（1024 字节）
            if (!line.startsWith("MemAvailable:")) continue;
            String[] fields = line.substring("MemAvailable:".length()).trim().split("\\s+");
            if (fields.length == 0) return -1;
            try {
                return Long.parseLong(fields[0]) * 1024L;
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        return -1;
    }

    /**
     * macOS 的可回收内存。getFreePhysicalMemorySize() 只统计 free pages，而 macOS 会把空闲内存
     * 尽量用作缓存，free 常年接近 0——直接拿它算已用，一台空闲的机器也会显示 95% 以上。
     * 这里改按 vm_stat 的 free + inactive + speculative + purgeable 计算，与 MemAvailable 同义。
     *
     * @return 字节数；非 macOS、vm_stat 不可用或超时返回 -1
     */
    private static long macAvailable() {
        if (!isMac()) return -1;

        long now = System.currentTimeMillis();
        long cached = macAvailableCache;
        if (now - macAvailableAt < MAC_MEMORY_TTL_MILLIS) return cached;

        // 先置时间戳再取值：并发抓取时最多多跑几次 vm_stat，不会读到被另一个线程写坏的状态
        macAvailableAt = now;
        long value = readMacAvailable();
        macAvailableCache = value;
        return value;
    }

    private static long readMacAvailable() {
        Process process = null;
        try {
            process = new ProcessBuilder("vm_stat").redirectErrorStream(true).start();
            // 先等退出再读输出：vm_stat 的输出不到 1 KB，远小于管道缓冲，不会因未读而卡死；
            // 反过来先读的话，子进程一旦卡住就会一直阻塞，超时形同虚设
            if (!process.waitFor(300, TimeUnit.MILLISECONDS)) {
                return -1;
            }
            if (process.exitValue() != 0) return -1;

            List<String> lines = new ArrayList<>();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.US_ASCII))) {
                String line;
                while ((line = reader.readLine()) != null) lines.add(line);
            }
            return parseVmStat(lines);
        } catch (IOException | RuntimeException e) {
            // 受限环境（无 PATH、被安全管理器拦截）下拿不到 vm_stat 属于正常情况，按缺失值处理
            return -1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        } finally {
            if (process != null) process.destroy();
        }
    }

    /**
     * 解析 vm_stat：首行给出页大小，之后是各类页计数。
     *
     * @return 可回收字节数；缺页大小或缺任一计数时返回 -1
     */
    static long parseVmStat(List<String> lines) {
        long pageSize = -1;
        long free = -1, inactive = -1, speculative = -1, purgeable = -1;
        for (String line : lines) {
            if (pageSize < 0) {
                int at = line.indexOf("page size of ");
                if (at >= 0) pageSize = leadingNumber(line.substring(at + "page size of ".length()));
            }
            if (free < 0) free = countAfter(line, "Pages free:");
            if (inactive < 0) inactive = countAfter(line, "Pages inactive:");
            if (speculative < 0) speculative = countAfter(line, "Pages speculative:");
            if (purgeable < 0) purgeable = countAfter(line, "Pages purgeable:");
        }
        if (pageSize <= 0 || free < 0 || inactive < 0 || speculative < 0 || purgeable < 0) return -1;
        return (free + inactive + speculative + purgeable) * pageSize;
    }

    // "Pages free:   5965." —— 取前缀后的第一个数字，行尾的点号是 vm_stat 的格式
    private static long countAfter(String line, String prefix) {
        if (!line.startsWith(prefix)) return -1;
        return leadingNumber(line.substring(prefix.length()));
    }

    private static long leadingNumber(String text) {
        int i = 0;
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) i++;
        int start = i;
        while (i < text.length() && Character.isDigit(text.charAt(i))) i++;
        if (i == start) return -1;
        try {
            return Long.parseLong(text.substring(start, i));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static boolean isMac() {
        return System.getProperty("os.name", "").startsWith("Mac");
    }

    private static void collectDisk(Set<Metric> metrics) {
        Set<String> seen = new HashSet<>();
        // Linux 优先按挂载表逐挂载点取容量：FileStore 只给设备名，多个 tmpfs 挂载的 device 都是 "tmpfs"，
        // 既分不清是 /dev/shm 还是 /run，也会在去重时互相吞掉；管理员要看的是挂载点
        if (Files.isReadable(PROC_MOUNTS) && collectDiskFromMounts(metrics, seen)) return;

        // 其它平台没有挂载表，退回 FileStore：拿不到挂载点，mount 标签留空，标签集与 Linux 保持同一组
        collectDiskFromFileStores(metrics, seen);
    }

    /**
     * @return 是否成功读取挂载表；读失败时由调用方退回 FileStore
     */
    private static boolean collectDiskFromMounts(Set<Metric> metrics, Set<String> seen) {
        List<String> lines;
        try {
            lines = Files.readAllLines(PROC_MOUNTS, StandardCharsets.US_ASCII);
        } catch (IOException e) {
            return false;
        }

        for (String[] mount : parseProcMounts(lines)) {
            File dir = new File(mount[1]);
            // 已卸载但残留的挂载点：statvfs 会落到上一级文件系统，容量是别人的，不能算成这个挂载点
            // 单文件 bind mount（容器里的 /etc/hosts、/etc/resolv.conf）同样落在这里：
            // 它报的是宿主机根分区的容量，与这个挂载点无关
            if (!dir.isDirectory()) continue;
            // /proc/keys、/proc/timer_list 是 tmpfs，类型上像真实容量，语义上不是磁盘
            if (isPseudoMount(mount[1])) continue;
            try {
                addDisk(metrics, seen, mount[0], mount[2], mount[1], dir.getTotalSpace(), dir.getUsableSpace());
            } catch (RuntimeException e) {
                // 单个挂载点不可读（权限、NFS 掉线）不该拖掉整机磁盘指标
            }
        }
        return true;
    }

    private static boolean isPseudoMount(String mount) {
        for (String prefix : PSEUDO_MOUNT_PREFIXES) {
            if (mount.startsWith(prefix)) return true;
        }
        return false;
    }

    /**
     * @return 每项为 {设备, 挂载点, 文件系统类型}；伪文件系统与残缺行跳过
     */
    static List<String[]> parseProcMounts(List<String> lines) {
        List<String[]> mounts = new ArrayList<>();
        for (String line : lines) {
            String[] fields = line.trim().split("\\s+");
            // 格式：设备 挂载点 类型 选项 0 0
            if (fields.length < 3) continue;
            String fs = fields[2];
            if (PSEUDO_FS.contains(fs)) continue;
            mounts.add(new String[]{unescapeMount(fields[0]), unescapeMount(fields[1]), fs});
        }
        return mounts;
    }

    // /proc/mounts 用八进制转义表示空白与反斜杠，不还原会让标签值里出现 "\040" 这种原文
    private static String unescapeMount(String value) {
        if (value.indexOf('\\') < 0) return value;
        return value.replace("\\040", " ").replace("\\011", "\t")
                .replace("\\012", "\n").replace("\\134", "\\");
    }

    private static void collectDiskFromFileStores(Set<Metric> metrics, Set<String> seen) {
        for (FileStore store : FileSystems.getDefault().getFileStores()) {
            String type;
            String device;
            try {
                type = store.type();
                device = store.name();
            } catch (RuntimeException e) {
                continue; // 个别平台的 FileStore 取值即抛错，跳过这一挂载点即可
            }
            if (PSEUDO_FS.contains(type)) continue;

            try {
                // 只读挂载（APFS 系统快照、只读数据盘）写不进去，容量告警对它没有意义，
                // 却会把同一 APFS 容器的多份快照都算成独立磁盘
                if (store.isReadOnly()) continue;
                addDisk(metrics, seen, device, type, "", store.getTotalSpace(), store.getUsableSpace());
            } catch (IOException | UnsupportedOperationException e) {
                // 平台不支持或挂载点暂时不可读
            }
        }
    }

    private static void addDisk(Set<Metric> metrics, Set<String> seen,
                                String device, String fs, String mount, long total, long usable) {
        // 取不到容量（已卸载、空设备）或平台不支持可用空间时不出样本
        if (!isPlausibleCapacity(total, usable)) return;

        // APFS 各卷共享容器空间，FileStore 报的是容器级容量：按卷去重会让同一块盘报四遍，
        // 标签也用容器名，避免看板上出现四个"独立的 494 GB 磁盘"
        String storage = apfsContainer(device);

        // 同一设备多次出现（bind mount、容器里的 /etc/hosts 等）很常见：标签相同就是同一条序列，
        // 重复上报会让渲染层判为 duplicate series 并丢掉整批 exposition，所以按三个标签去重
        if (!seen.add(storage + '\0' + mount + '\0' + fs)) return;

        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("device", storage);
        labels.put("mount", mount);
        labels.put("fs", fs);
        metrics.add(Metric.of("disk_total_bytes", total, GAUGE, labels));
        metrics.add(Metric.of("disk_usable_bytes", usable, GAUGE, labels));
        // 已用 = 总量 - 可用：巨块预留等不可用空间计入已用，与 df 的 Use% 同口径
        metrics.add(Metric.of("disk_used_bytes", total - usable, GAUGE, labels));
    }

    /**
     * 把 APFS 卷名归并到容器名：/dev/disk3s5 -> /dev/disk3；其它命名原样返回。
     */
    static String apfsContainer(String device) {
        Matcher matcher = APFS_VOLUME.matcher(device);
        return matcher.matches() ? matcher.group(1) : device;
    }

    /**
     * 容量是否可信：没有 statvfs 实现的文件系统会用 Long.MAX_VALUE 之类的哨兵值冒充容量，
     * 可用大于总量也说明两个数字不是同一口径，宁缺勿滥。
     */
    static boolean isPlausibleCapacity(long total, long usable) {
        return total > 0 && usable >= 0
                && total <= MAX_PLAUSIBLE_CAPACITY && usable <= MAX_PLAUSIBLE_CAPACITY
                && usable <= total;
    }

    private static void collectNetwork(Set<Metric> metrics) {
        // 非 Linux 平台没有 /proc/net/dev：网络字节指标缺失，其余系统指标照常上报
        if (!Files.isReadable(PROC_NET_DEV)) return;

        List<String> lines;
        try {
            lines = Files.readAllLines(PROC_NET_DEV, StandardCharsets.US_ASCII);
        } catch (IOException e) {
            return;
        }

        for (Map.Entry<String, long[]> entry : parseProcNetDev(lines).entrySet()) {
            Map<String, String> labels = Collections.singletonMap("interface", entry.getKey());
            metrics.add(Metric.of("network_receive_bytes_total", entry.getValue()[0], COUNTER, labels));
            metrics.add(Metric.of("network_transmit_bytes_total", entry.getValue()[1], COUNTER, labels));
        }
    }

    /**
     * 解析 /proc/net/dev：每行「接口: 接收16列 发送16列」，取第 1 列接收字节与第 9 列发送字节。
     * 只做计数，不做速率：原始字节是内核累计值（counter），速率交给抓取端按间隔计算，
     * 采集侧自己算速率会在多次抓取时给出互相矛盾的值。
     *
     * @return 接口名 -> {接收字节, 发送字节}；表头与残缺行跳过
     */
    static Map<String, long[]> parseProcNetDev(List<String> lines) {
        Map<String, long[]> counters = new LinkedHashMap<>();
        for (String line : lines) {
            int colon = line.indexOf(':');
            // 前两行是表头，不含冒号；Linux 接口名不允许冒号，所以第一个冒号必然是分隔符
            if (colon <= 0) continue;

            String face = line.substring(0, colon).trim();
            String[] fields = line.substring(colon + 1).trim().split("\\s+");
            // 收发各 8 列（含多播、压缩等），不足 16 列说明格式不符，跳过
            if (face.isEmpty() || fields.length < 16) continue;

            try {
                counters.put(face, new long[]{Long.parseLong(fields[0]), Long.parseLong(fields[8])});
            } catch (NumberFormatException e) {
                // 计数器溢出为负或内核改了格式：该行跳过，不让一个异常接口拖掉整机的网络指标
            }
        }
        return counters;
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
