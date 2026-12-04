package qingzhou.app.springboot;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

import javax.management.MBeanServerConnection;
import javax.management.ObjectName;
import javax.management.openmbean.CompositeData;

/**
 * 监控数据采集：
 * <ul>
 *   <li>JVM / 内存 / 线程 / GC / 类加载 / 操作系统指标取自目标进程自带的 java.lang MBean；</li>
 *   <li>常驻内存与监听端口靠 ps / lsof（平台能力差异，取不到时省略）；</li>
 *   <li>不读取目标应用自身 MBean，无需目标启用 JMX 或 Actuator。</li>
 * </ul>
 */
final class JvmMetrics {
    private JvmMetrics() {
    }

    static Map<String, String> metrics(MBeanServerConnection server, Properties properties, long pid) throws Exception {
        Map<String, String> stats = new LinkedHashMap<>();
        stats.put("statsTime", DateKit.now());
        stats.put("pid", String.valueOf(pid));

        runtime(stats, server, properties);
        memory(stats, server);
        threads(stats, server);
        classes(stats, server);
        gcTotals(stats, server);
        operatingSystem(stats, server, pid);
        return stats;
    }

    private static void runtime(Map<String, String> stats, MBeanServerConnection server, Properties properties) {
        Long startTime = Diagnostics.longAttr(server, Diagnostics.RUNTIME, "StartTime");
        if (startTime != null) stats.put("startTime", DateKit.format(new Date(startTime)));
        Long uptime = Diagnostics.longAttr(server, Diagnostics.RUNTIME, "Uptime");
        if (uptime != null) stats.put("uptimeHours", String.format(Locale.ROOT, "%.2f", uptime / 3600000.0));

        put(stats, "jvmName", Diagnostics.text(server, Diagnostics.RUNTIME, "VmName"));
        put(stats, "jvmVendor", Diagnostics.text(server, Diagnostics.RUNTIME, "VmVendor"));
        put(stats, "javaVersion", properties.getProperty("java.version"));
        put(stats, "javaHome", properties.getProperty("java.home"));
        put(stats, "userDir", properties.getProperty("user.dir"));
        put(stats, "springProfiles", properties.getProperty("spring.profiles.active"));
        put(stats, "commandLine", Masking.argument(properties.getProperty("sun.java.command")));

        Object inputArguments = Diagnostics.raw(server, Diagnostics.RUNTIME, "InputArguments");
        if (inputArguments instanceof Object[]) {
            List<String> args = new ArrayList<>();
            for (Object arg : (Object[]) inputArguments) {
                if (arg != null) args.add(Masking.argument(String.valueOf(arg)));
            }
            stats.put("vmArgs", String.join(" ", args));
        }
    }

    private static void memory(Map<String, String> stats, MBeanServerConnection server) {
        Map<String, Long> heap = Diagnostics.usage(server, Diagnostics.MEMORY, "HeapMemoryUsage");
        if (heap != null) {
            long used = value(heap, "used");
            long committed = value(heap, "committed");
            long max = value(heap, "max");
            long maxForPercent = max > 0 ? max : committed;
            stats.put("heapUsedMb", Diagnostics.mb(used));
            stats.put("heapCommittedMb", Diagnostics.mb(committed));
            stats.put("heapMaxMb", Diagnostics.mb(maxForPercent));
            stats.put("heapUsedPercent", maxForPercent == 0 ? "0"
                    : String.format(Locale.ROOT, "%.2f", used * 100.0 / maxForPercent));
        }

        Map<String, Long> nonHeap = Diagnostics.usage(server, Diagnostics.MEMORY, "NonHeapMemoryUsage");
        if (nonHeap != null) {
            stats.put("nonHeapUsedMb", Diagnostics.mb(value(nonHeap, "used")));
            stats.put("nonHeapCommittedMb", Diagnostics.mb(value(nonHeap, "committed")));
            long max = value(nonHeap, "max");
            stats.put("nonHeapMaxMb", Diagnostics.mb(max > 0 ? max : value(nonHeap, "committed")));
        }

        Long pending = Diagnostics.longAttr(server, Diagnostics.MEMORY, "ObjectPendingFinalizationCount");
        if (pending != null) stats.put("pendingFinalizationCount", String.valueOf(pending));
    }

    private static void threads(Map<String, String> stats, MBeanServerConnection server) {
        put(stats, "threadCount", number(Diagnostics.longAttr(server, Diagnostics.THREADING, "ThreadCount")));
        put(stats, "peakThreadCount", number(Diagnostics.longAttr(server, Diagnostics.THREADING, "PeakThreadCount")));
        put(stats, "daemonThreadCount", number(Diagnostics.longAttr(server, Diagnostics.THREADING, "DaemonThreadCount")));
        put(stats, "totalStartedThreadCount",
                number(Diagnostics.longAttr(server, Diagnostics.THREADING, "TotalStartedThreadCount")));
        stats.put("deadlockedThreadCount", String.valueOf(Diagnostics.deadlockedThreadIds(server).size()));
    }

    private static void classes(Map<String, String> stats, MBeanServerConnection server) {
        put(stats, "loadedClassCount", number(Diagnostics.longAttr(server, Diagnostics.CLASS_LOADING, "LoadedClassCount")));
        put(stats, "totalLoadedClassCount",
                number(Diagnostics.longAttr(server, Diagnostics.CLASS_LOADING, "TotalLoadedClassCount")));
        put(stats, "unloadedClassCount",
                number(Diagnostics.longAttr(server, Diagnostics.CLASS_LOADING, "UnloadedClassCount")));
    }

    private static void gcTotals(Map<String, String> stats, MBeanServerConnection server) {
        long count = 0;
        long time = 0;
        try {
            for (ObjectName name : Diagnostics.names(server, "java.lang:type=GarbageCollector,*")) {
                Long collectorCount = Diagnostics.longAttr(server, name.getCanonicalName(), "CollectionCount");
                Long collectorTime = Diagnostics.longAttr(server, name.getCanonicalName(), "CollectionTime");
                if (collectorCount != null) count += collectorCount;
                if (collectorTime != null) time += collectorTime;
            }
        } catch (Exception e) {
            throw new IllegalStateException("读取 GC 指标失败", e);
        }
        stats.put("gcCount", String.valueOf(count));
        stats.put("gcTimeMs", String.valueOf(time));
    }

    private static void operatingSystem(Map<String, String> stats, MBeanServerConnection server, long pid) {
        Double processCpu = Diagnostics.doubleAttr(server, Diagnostics.OS, "ProcessCpuLoad");
        if (processCpu != null && processCpu >= 0) stats.put("processCpuPercent", Diagnostics.percent(processCpu));

        // JDK 14+ 将 SystemCpuLoad 更名为 CpuLoad，优先取新名
        Double systemCpu = Diagnostics.doubleAttr(server, Diagnostics.OS, "CpuLoad");
        if (systemCpu == null) systemCpu = Diagnostics.doubleAttr(server, Diagnostics.OS, "SystemCpuLoad");
        if (systemCpu != null && systemCpu >= 0) stats.put("systemCpuPercent", Diagnostics.percent(systemCpu));

        Double loadAverage = Diagnostics.doubleAttr(server, Diagnostics.OS, "SystemLoadAverage");
        if (loadAverage != null && loadAverage >= 0) {
            stats.put("systemLoadAverage", String.format(Locale.ROOT, "%.2f", loadAverage));
        }
        put(stats, "availableProcessors", number(Diagnostics.longAttr(server, Diagnostics.OS, "AvailableProcessors")));

        Long totalPhysical = Diagnostics.longAttr(server, Diagnostics.OS, "TotalPhysicalMemorySize");
        Long freePhysical = Diagnostics.longAttr(server, Diagnostics.OS, "FreePhysicalMemorySize");
        if (totalPhysical != null) stats.put("physicalTotalMb", Diagnostics.mb(totalPhysical));
        if (freePhysical != null) stats.put("physicalFreeMb", Diagnostics.mb(freePhysical));
        if (totalPhysical != null && freePhysical != null && totalPhysical > 0) {
            stats.put("physicalUsedPercent",
                    String.format(Locale.ROOT, "%.2f", (totalPhysical - freePhysical) * 100.0 / totalPhysical));
        }

        Long totalSwap = Diagnostics.longAttr(server, Diagnostics.OS, "TotalSwapSpaceSize");
        Long freeSwap = Diagnostics.longAttr(server, Diagnostics.OS, "FreeSwapSpaceSize");
        if (totalSwap != null) stats.put("swapTotalMb", Diagnostics.mb(totalSwap));
        if (freeSwap != null) stats.put("swapFreeMb", Diagnostics.mb(freeSwap));

        put(stats, "openFileCount", number(Diagnostics.longAttr(server, Diagnostics.OS, "OpenFileDescriptorCount")));
        put(stats, "maxFileCount", number(Diagnostics.longAttr(server, Diagnostics.OS, "MaxFileDescriptorCount")));

        Long committedVirtual = Diagnostics.longAttr(server, Diagnostics.OS, "CommittedVirtualMemorySize");
        if (committedVirtual != null) stats.put("committedVirtualMb", Diagnostics.mb(committedVirtual));

        Long rssKb = rssKb(String.valueOf(pid));
        if (rssKb != null && rssKb > 0) {
            stats.put("rssMb", String.format(Locale.ROOT, "%.2f", rssKb / 1024.0));
            if (totalPhysical != null && totalPhysical > 0) {
                stats.put("rssPercent", String.format(Locale.ROOT, "%.2f", rssKb * 1024.0 * 100 / totalPhysical));
            }
        }

        String ports = listeningPorts(String.valueOf(pid));
        if (ports != null && !ports.isEmpty()) stats.put("listeningPorts", ports);
    }

    /** 内存池用量列表（堆 / 非堆分区）。 */
    static List<Map<String, String>> memoryPoolRows(MBeanServerConnection server) throws Exception {
        List<Map<String, String>> rows = new ArrayList<>();
        for (ObjectName name : Diagnostics.names(server, "java.lang:type=MemoryPool,*")) {
            String mbean = name.getCanonicalName();
            Map<String, String> row = new LinkedHashMap<>();
            row.put("name", name.getKeyProperty("name"));
            put(row, "type", Diagnostics.text(server, mbean, "Type"));
            usageRow(row, "", Diagnostics.usage(server, mbean, "Usage"));
            usageRow(row, "peak", Diagnostics.usage(server, mbean, "PeakUsage"));
            usageRow(row, "collection", Diagnostics.usage(server, mbean, "CollectionUsage"));
            put(row, "managers", Diagnostics.join(Diagnostics.raw(server, mbean, "MemoryManagerNames")));
            rows.add(row);
        }
        rows.sort(Comparator.comparing(row -> row.getOrDefault("type", "") + row.getOrDefault("name", "")));
        return rows;
    }

    private static void usageRow(Map<String, String> row, String prefix, Map<String, Long> usage) {
        if (usage == null) return;
        // 基础用量用 usedMb/committedMb/maxMb，峰值与 GC 后用量加前缀：peakUsedMb、collectionUsedMb
        String usedKey = prefix.isEmpty() ? "usedMb" : prefix + "UsedMb";
        String committedKey = prefix.isEmpty() ? "committedMb" : prefix + "CommittedMb";
        String maxKey = prefix.isEmpty() ? "maxMb" : prefix + "MaxMb";
        row.put(usedKey, Diagnostics.mb(value(usage, "used")));
        row.put(committedKey, Diagnostics.mb(value(usage, "committed")));
        long max = value(usage, "max");
        if (max > 0) row.put(maxKey, Diagnostics.mb(max));
    }

    /** 各垃圾回收器统计，含最近一次 GC 的耗时与结束时间。 */
    static List<Map<String, String>> gcRows(MBeanServerConnection server) throws Exception {
        List<Map<String, String>> rows = new ArrayList<>();
        // GcInfo.endTime 是"距 JVM 启动的毫秒数"，需叠加 StartTime 才能转成绝对时间
        Long jvmStartTime = Diagnostics.longAttr(server, Diagnostics.RUNTIME, "StartTime");
        for (ObjectName name : Diagnostics.names(server, "java.lang:type=GarbageCollector,*")) {
            String mbean = name.getCanonicalName();
            Map<String, String> row = new LinkedHashMap<>();
            row.put("name", name.getKeyProperty("name"));
            Long count = Diagnostics.longAttr(server, mbean, "CollectionCount");
            Long time = Diagnostics.longAttr(server, mbean, "CollectionTime");
            row.put("count", count == null ? "" : String.valueOf(count));
            row.put("timeMs", time == null ? "" : String.valueOf(time));
            if (count != null && time != null && count > 0) {
                row.put("avgTimeMs", String.format(Locale.ROOT, "%.2f", time / (double) count));
            }
            Object lastGc = Diagnostics.raw(server, mbean, "LastGcInfo");
            if (lastGc instanceof CompositeData) {
                Long duration = Diagnostics.compositeLong((CompositeData) lastGc, "duration");
                Long endTime = Diagnostics.compositeLong((CompositeData) lastGc, "endTime");
                if (duration != null) row.put("lastDurationMs", String.valueOf(duration));
                if (endTime != null && jvmStartTime != null) {
                    row.put("lastEndTime", DateKit.format(new Date(jvmStartTime + endTime)));
                }
            }
            rows.add(row);
        }
        rows.sort(Comparator.comparing(row -> row.getOrDefault("name", "")));
        return rows;
    }

    private static Long rssKb(String pid) {
        try {
            Process process = new ProcessBuilder("ps", "-o", "rss=", "-p", pid).start();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line = reader.readLine();
                return line == null || line.trim().isEmpty() ? null : Long.parseLong(line.trim());
            } finally {
                process.destroy();
            }
        } catch (Exception e) {
            // Windows 等无 ps 的平台取不到常驻内存，省略该指标
            return null;
        }
    }

    private static String listeningPorts(String pid) {
        try {
            Process process = new ProcessBuilder("lsof", "-nP", "-a", "-p", pid, "-iTCP", "-sTCP:LISTEN", "-Fn").start();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                List<String> addresses = new ArrayList<>();
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("n") && line.length() > 1) {
                        String address = line.substring(1);
                        if (!addresses.contains(address)) addresses.add(address);
                    }
                }
                return String.join(", ", addresses);
            } finally {
                process.destroy();
            }
        } catch (Exception e) {
            // 无 lsof 的平台省略监听端口
            return "";
        }
    }

    private static long value(Map<String, Long> usage, String key) {
        Long value = usage.get(key);
        return value == null ? 0 : value;
    }

    private static String number(Long value) {
        return value == null ? null : String.valueOf(value);
    }

    private static void put(Map<String, String> stats, String key, String value) {
        if (value != null && !value.isEmpty()) stats.put(key, value);
    }
}
