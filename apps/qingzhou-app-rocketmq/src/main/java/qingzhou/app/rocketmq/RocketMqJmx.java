package qingzhou.app.rocketmq;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.management.MBeanServerConnection;
import javax.management.ObjectName;
import javax.management.openmbean.CompositeData;
import javax.management.remote.JMXConnector;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;

/**
 * 本地 attach 到运行中的 Broker JVM，读取 java.lang 等平台 MBean。
 * <p>
 * 实测 RocketMQ 4.x 默认不注册 Broker 业务 MBean（域仅有 JMImplementation/com.sun.management/java.*），
 * 因此本类只提供 JVM/OS 指标；主题、队列与 TPS 由 {@link RocketMqAdmin} 通过 mqadmin 获取。
 * JDK 8 的 attach API 在 tools.jar 中且不在启动 classpath，故按需用独立类加载器加载。
 */
final class RocketMqJmx {
    private static RocketMqJmx shared;

    private final String home;
    private final long pid;
    private final JMXConnector connector;
    private final MBeanServerConnection mBeanServer;

    static synchronized RocketMqJmx get(String home, long pid) throws Exception {
        if (shared == null || !shared.home.equals(home) || shared.pid != pid) {
            if (shared != null) shared.close();
            shared = new RocketMqJmx(home, pid);
        }
        return shared;
    }

    private static synchronized void invalidate() {
        if (shared == null) return;
        shared.close();
        shared = null;
    }

    interface Reader<T> {
        T read(RocketMqJmx jmx) throws Exception;
    }

    static <T> T read(String home, long pid, Reader<T> reader) throws Exception {
        try {
            return reader.read(get(home, pid));
        } catch (Exception e) {
            invalidate();
            return reader.read(get(home, pid));
        }
    }

    private RocketMqJmx(String home, long pid) throws Exception {
        this.home = home;
        this.pid = pid;
        Class<?> vmClass = attachClass();
        Object vm = attach(vmClass, pid);
        try {
            Object properties = vmClass.getMethod("getSystemProperties").invoke(vm);
            String command = properties instanceof java.util.Properties
                    ? ((java.util.Properties) properties).getProperty("sun.java.command", "") : "";
            if (!command.contains("BrokerStartup")) throw new RocketMqNotRunningException(home);
            String address = (String) vmClass.getMethod("startLocalManagementAgent").invoke(vm);
            connector = JMXConnectorFactory.connect(new JMXServiceURL(address), null);
            mBeanServer = connector.getMBeanServerConnection();
        } finally {
            try {
                vmClass.getMethod("detach").invoke(vm);
            } catch (Exception ignored) {
                // detach 失败不影响已建立的 JMX 连接
            }
        }
    }

    private void close() {
        if (connector == null) return;
        try {
            connector.close();
        } catch (Exception ignored) {
            // 关闭失败不影响重连
        }
    }

    Map<String, String> jvmStats() throws Exception {
        Map<String, String> stats = new LinkedHashMap<>();
        stats.put("statsTime", DateKit.now());
        addJvmStats(stats);
        return stats;
    }

    Map<String, String> systemStats() throws Exception {
        Map<String, String> stats = new LinkedHashMap<>();
        stats.put("statsTime", DateKit.now());
        addProcessStats(stats);
        return stats;
    }

    private void addJvmStats(Map<String, String> stats) throws Exception {
        ObjectName memory = new ObjectName("java.lang:type=Memory");
        long heapUsed = compositeNumber(memory, "HeapMemoryUsage", "used");
        long heapMax = compositeNumber(memory, "HeapMemoryUsage", "max");
        if (heapMax <= 0) { // MBean 契约：max 为 -1 表示上限未定义，退化为已提交内存
            heapMax = compositeNumber(memory, "HeapMemoryUsage", "committed");
        }
        stats.put("heapUsedMb", mb(heapUsed));
        stats.put("heapMaxMb", mb(heapMax));
        stats.put("heapUsedPercent",
                heapMax == 0 ? "0" : String.format(Locale.ROOT, "%.2f", heapUsed * 100.0 / heapMax));
        stats.put("nonHeapUsedMb", mb(compositeNumber(memory, "NonHeapMemoryUsage", "used")));

        ObjectName os = new ObjectName("java.lang:type=OperatingSystem");
        putIfPresent(stats, "processCpuPercent", percent(os, "ProcessCpuLoad"));

        ObjectName threading = new ObjectName("java.lang:type=Threading");
        stats.put("jvmThreadCount", whole(threading, "ThreadCount"));

        long gcCount = 0, gcTime = 0;
        for (ObjectName name : names("java.lang:type=GarbageCollector,*")) {
            gcCount += number(name, "CollectionCount");
            gcTime += number(name, "CollectionTime");
        }
        stats.put("gcCount", String.valueOf(gcCount));
        stats.put("gcTimeMs", String.valueOf(gcTime));

        stats.put("loadedClassCount", whole(new ObjectName("java.lang:type=ClassLoading"), "LoadedClassCount"));
        stats.put("uptimeHours", String.format(Locale.ROOT, "%.1f",
                number(new ObjectName("java.lang:type=Runtime"), "Uptime") / 3600000.0));
    }

    private void addProcessStats(Map<String, String> stats) throws Exception {
        stats.put("pid", String.valueOf(pid));
        ObjectName runtime = new ObjectName("java.lang:type=Runtime");
        stats.put("startTime", DateKit.format(new Date((long) number(runtime, "StartTime"))));
        stats.put("jvmName", attribute(runtime, "VmName") + " " + attribute(runtime, "VmVersion"));
        stats.put("vmArgs", String.join(" ", (String[]) mBeanServer.getAttribute(runtime, "InputArguments")));

        ObjectName os = new ObjectName("java.lang:type=OperatingSystem");
        long rssKb = rssKb();
        long totalBytes = (long) number(os, "TotalPhysicalMemorySize");
        stats.put("rssMb", String.format(Locale.ROOT, "%.2f", rssKb / 1024.0));
        putIfPresent(stats, "rssPercent",
                totalBytes == 0 ? "0" : String.format(Locale.ROOT, "%.2f", rssKb * 1024.0 * 100 / totalBytes));
        putIfPresent(stats, "systemCpuPercent", percent(os, "SystemCpuLoad"));
        stats.put("physicalTotalMb", mb(totalBytes));
        stats.put("physicalFreeMb", mb((long) number(os, "FreePhysicalMemorySize")));
        stats.put("openFileCount", whole(os, "OpenFileDescriptorCount"));
        stats.put("maxFileCount", whole(os, "MaxFileDescriptorCount"));
    }

    /** 常驻内存 JDK 未暴露，按 ps 读取；非 ps 平台返回 0。 */
    private long rssKb() {
        try {
            Process process = new ProcessBuilder("ps", "-o", "rss=", "-p", String.valueOf(pid)).start();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line = reader.readLine();
                return line == null || line.trim().isEmpty() ? 0 : Long.parseLong(line.trim());
            } finally {
                process.destroy();
            }
        } catch (Exception e) {
            return 0;
        }
    }

    private long compositeNumber(ObjectName name, String attribute, String item) throws Exception {
        Object value = mBeanServer.getAttribute(name, attribute);
        Object item0 = value instanceof CompositeData ? ((CompositeData) value).get(item) : null;
        return item0 instanceof Number ? ((Number) item0).longValue() : 0;
    }

    /** JVM CPU 负载为 0.0~1.0，-1 表示不可用，此时不输出该指标。 */
    private String percent(ObjectName name, String attribute) throws Exception {
        Object value = mBeanServer.getAttribute(name, attribute);
        if (!(value instanceof Number)) return null;
        double number = ((Number) value).doubleValue();
        return number < 0 ? null : String.format(Locale.ROOT, "%.2f", number * 100);
    }

    private String whole(ObjectName name, String attribute) throws Exception {
        return String.valueOf((long) number(name, attribute));
    }

    private String attribute(ObjectName name, String attribute) throws Exception {
        Object value = mBeanServer.getAttribute(name, attribute);
        return value == null ? "" : String.valueOf(value);
    }

    private double number(ObjectName name, String attribute) throws Exception {
        Object value = mBeanServer.getAttribute(name, attribute);
        return value instanceof Number ? ((Number) value).doubleValue() : Double.NaN;
    }

    private Set<ObjectName> names(String pattern) throws Exception {
        return mBeanServer.queryNames(new ObjectName(pattern), null);
    }

    private static void putIfPresent(Map<String, String> stats, String key, String value) {
        if (value != null && !value.isEmpty()) stats.put(key, value);
    }

    private static String mb(long bytes) {
        return String.format(Locale.ROOT, "%.2f", bytes / 1024.0 / 1024.0);
    }

    private static Object attach(Class<?> vmClass, long pid) throws Exception {
        return vmClass.getMethod("attach", String.class).invoke(null, String.valueOf(pid));
    }

    /**
     * JDK 8 用 tools.jar，JDK 9+ 由系统类加载器加载 jdk.attach；attach 后核对主类，防止 PID 复用连错进程。
     */
    private static Class<?> attachClass() throws Exception {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        try {
            return loader.loadClass("com.sun.tools.attach.VirtualMachine");
        } catch (ClassNotFoundException e) {
            File javaHome = new File(System.getProperty("java.home"));
            if ("jre".equals(javaHome.getName()) && javaHome.getParentFile() != null) javaHome = javaHome.getParentFile();
            File tools = new File(javaHome, "lib/tools.jar");
            if (!tools.isFile()) throw new IllegalStateException("attach API not available: " + tools);
            URLClassLoader urlLoader = new URLClassLoader(new URL[]{tools.toURI().toURL()},
                    ClassLoader.getSystemClassLoader());
            return urlLoader.loadClass("com.sun.tools.attach.VirtualMachine");
        }
    }
}
