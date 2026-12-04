package qingzhou.app.jetty;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import javax.management.MBeanServerConnection;
import javax.management.ObjectName;
import javax.management.openmbean.CompositeData;

/**
 * 监控数据采集：
 * <ul>
 *   <li>JVM 与进程/系统指标取自目标进程自带的 java.lang MBean（无需 Jetty 启用 JMX）；</li>
 *   <li>Connector 运行状态依靠端口探测与本机 lsof 连接统计。</li>
 * </ul>
 */
final class JettyMetrics {

    private JettyMetrics() {
    }

    /** JVM 指标：内存、CPU、线程、GC、运行时长。 */
    static Map<String, String> jvmStats(MBeanServerConnection server) throws Exception {
        Map<String, String> stats = new LinkedHashMap<>();
        stats.put("statsTime", DateKit.now());

        ObjectName memory = new ObjectName("java.lang:type=Memory");
        long heapUsed = compositeNumber(server, memory, "HeapMemoryUsage", "used");
        long heapMax = compositeNumber(server, memory, "HeapMemoryUsage", "max");
        if (heapMax <= 0) { // MBean 契约：max 为 -1 表示上限未定义，退化为已提交内存
            heapMax = compositeNumber(server, memory, "HeapMemoryUsage", "committed");
        }
        stats.put("heapUsedMb", mb(heapUsed));
        stats.put("heapMaxMb", mb(heapMax));
        // 保留两位小数：堆占用常低于 1%，取整会恒显 0，仪表图无法反映真实水位
        stats.put("heapUsedPercent", heapMax == 0 ? "0" : String.format("%.2f", heapUsed * 100.0 / heapMax));
        stats.put("nonHeapUsedMb", mb(compositeNumber(server, memory, "NonHeapMemoryUsage", "used")));

        ObjectName os = new ObjectName("java.lang:type=OperatingSystem");
        stats.put("processCpuPercent", percent(server, os, "ProcessCpuLoad"));

        ObjectName threading = new ObjectName("java.lang:type=Threading");
        stats.put("jvmThreadCount", String.valueOf(number(server, threading, "ThreadCount")));

        long gcCount = 0, gcTime = 0;
        for (ObjectName name : names(server, "java.lang:type=GarbageCollector,*")) {
            gcCount += number(server, name, "CollectionCount");
            gcTime += number(server, name, "CollectionTime");
        }
        stats.put("gcCount", String.valueOf(gcCount));
        stats.put("gcTimeMs", String.valueOf(gcTime));

        stats.put("loadedClassCount", String.valueOf(
                number(server, new ObjectName("java.lang:type=ClassLoading"), "LoadedClassCount")));
        stats.put("uptimeHours", String.format("%.1f",
                number(server, new ObjectName("java.lang:type=Runtime"), "Uptime") / 3600000.0));
        return stats;
    }

    /** 进程级指标：PID、启动时间、常驻内存、文件句柄与 JVM 参数。 */
    static Map<String, String> systemStats(MBeanServerConnection server, String pid) throws Exception {
        Map<String, String> stats = new LinkedHashMap<>();
        stats.put("statsTime", DateKit.now());
        stats.put("pid", pid);

        ObjectName runtime = new ObjectName("java.lang:type=Runtime");
        stats.put("startTime", DateKit.format(new Date(number(server, runtime, "StartTime"))));
        stats.put("jvmName", attribute(server, runtime, "VmName") + " " + attribute(server, runtime, "VmVersion"));
        stats.put("vmArgs", String.join(" ", (String[]) server.getAttribute(runtime, "InputArguments")));

        ObjectName os = new ObjectName("java.lang:type=OperatingSystem");
        long rssKb = rssKb(pid);
        long totalBytes = number(server, os, "TotalPhysicalMemorySize");
        stats.put("rssMb", String.format("%.2f", rssKb / 1024.0));
        stats.put("rssPercent", totalBytes == 0 ? "0" : String.format("%.2f", rssKb * 1024.0 * 100 / totalBytes));
        stats.put("systemCpuPercent", percent(server, os, "SystemCpuLoad"));
        stats.put("physicalTotalMb", mb(totalBytes));
        stats.put("physicalFreeMb", mb(number(server, os, "FreePhysicalMemorySize")));
        stats.put("openFileCount", String.valueOf(number(server, os, "OpenFileDescriptorCount")));
        stats.put("maxFileCount", String.valueOf(number(server, os, "MaxFileDescriptorCount")));
        return stats;
    }

    /** Connector 运行指标：端口是否监听、当前已建立连接数。 */
    static Map<String, String> connectorStats(JettyJmx.ConnectorConfig connector) {
        Map<String, String> stats = new LinkedHashMap<>();
        stats.put("statsTime", DateKit.now());
        stats.put("listening", isListening(connector) ? "监听中" : "未监听");
        stats.put("currentConnections", String.valueOf(establishedConnections(connector.port)));
        return stats;
    }

    private static boolean isListening(JettyJmx.ConnectorConfig connector) {
        int port;
        try {
            port = Integer.parseInt(connector.port);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("Jetty Connector 端口配置无效: " + connector.port, e);
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(connector.probeHost(), port), 300);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 已建立连接数按 lsof 统计；Windows 等无 lsof 的平台返回 0（平台能力差异，不做替代实现）。
     */
    private static long establishedConnections(String port) {
        try {
            Process process = new ProcessBuilder("lsof", "-nP", "-iTCP:" + port, "-sTCP:ESTABLISHED").start();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                long count = 0;
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.contains("ESTABLISHED")) {
                        count++;
                    }
                }
                return count;
            } finally {
                process.destroy();
            }
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 常驻内存 JDK 未暴露，按操作系统 ps 读取；Windows 等无 ps 的平台返回 0（契约适配）。
     */
    private static long rssKb(String pid) {
        try {
            Process process = new ProcessBuilder("ps", "-o", "rss=", "-p", pid).start();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line = reader.readLine();
                return line == null || line.trim().isEmpty() ? 0 : Long.parseLong(line.trim());
            } finally {
                process.destroy();
            }
        } catch (Exception e) {
            return 0;
        }
    }

    private static long compositeNumber(MBeanServerConnection server, ObjectName name, String attribute, String item)
            throws Exception {
        Object value = server.getAttribute(name, attribute);
        Object itemValue = value instanceof CompositeData ? ((CompositeData) value).get(item) : null;
        return itemValue instanceof Number ? ((Number) itemValue).longValue() : 0;
    }

    /**
     * JVM CPU 负载返回 0.0~1.0，-1 表示当前平台不可用。
     * 保留两位小数：进程空闲时负载常低于 1%，取整会恒为 0，无法反映真实占用。
     */
    private static String percent(MBeanServerConnection server, ObjectName name, String attribute) throws Exception {
        Object value = server.getAttribute(name, attribute);
        double load = value instanceof Number ? ((Number) value).doubleValue() : -1;
        return load < 0 ? "-1" : String.format("%.2f", load * 100);
    }

    private static Set<ObjectName> names(MBeanServerConnection server, String pattern) throws Exception {
        return server.queryNames(new ObjectName(pattern), null);
    }

    private static long number(MBeanServerConnection server, ObjectName name, String attribute) {
        String value = attribute(server, name, attribute);
        return value.isEmpty() ? 0 : Long.parseLong(value);
    }

    private static String attribute(MBeanServerConnection server, ObjectName name, String attribute) {
        try {
            Object value = server.getAttribute(name, attribute);
            return value == null ? "" : String.valueOf(value);
        } catch (Exception e) {
            // 不同 JDK 版本暴露属性集合不同，缺失属性按空值展示
            return "";
        }
    }

    private static String mb(long bytes) {
        return String.format("%.2f", bytes / 1024.0 / 1024.0);
    }
}
