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
 * JDK 8 的 attach API 在 tools.jar 中且不在启动 classpath，故注入系统类加载器后按需加载，全 JVM 共享同一份 attach 类与 libattach。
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

    private static Class<?> attachClass;

    /**
     * JDK 8 用 tools.jar，JDK 9+ 由系统类加载器加载 jdk.attach；attach 后核对主类，防止 PID 复用连错进程。
     */
    private static synchronized Class<?> attachClass() throws Exception {
        if (attachClass != null) return attachClass;
        ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
        File toolsJar = toolsJar();
        if (toolsJar != null) {
            // 同一 JVM 内的多个应用都会 attach：若各自新建 URLClassLoader 加载 tools.jar，原生库 libattach
            // 会在第二处加载时报 already loaded in another classloader，使 attach 类初始化永久失败。
            // 须注入系统类加载器，全 JVM 共享同一个 VirtualMachine 类与 libattach。
            if (!(systemLoader instanceof URLClassLoader)) {
                throw new IllegalStateException("系统类加载器不是 URLClassLoader，无法注入 tools.jar：" + systemLoader.getClass().getName());
            }
            java.lang.reflect.Method addURL = URLClassLoader.class.getDeclaredMethod("addURL", URL.class);
            addURL.setAccessible(true);
            addURL.invoke(systemLoader, toolsJar.toURI().toURL());
            attachClass = Class.forName("com.sun.tools.attach.VirtualMachine", true, systemLoader);
        } else {
            try {
                // JDK 9+ 的 attach 类在 jdk.attach 模块内，Bundle 类加载器不可见，须由系统类加载器加载
                attachClass = Class.forName("com.sun.tools.attach.VirtualMachine", true, systemLoader);
            } catch (ClassNotFoundException e) {
                // JDK 8 的 attach 类只存在于 tools.jar，缺失说明当前是 JRE（或精简 JDK），无法 attach
                throw new IllegalStateException("未找到 tools.jar，当前 Java 运行环境不是完整 JDK，无法 attach RocketMQ 进程：java.home="
                        + System.getProperty("java.home"), e);
            }
        }
        return attachClass;
    }

    /**
     * JDK 8 的 tools.jar 可能在 java.home 下（java.home 为 JDK 根目录）或其上级 lib 下（java.home 为 jre 子目录），
     * 也可能只存在于 JAVA_HOME。JDK 9+ 无 tools.jar，返回 null。
     */
    private static File toolsJar() {
        File[] candidates = {
                new File(System.getProperty("java.home"), "lib/tools.jar"),
                new File(System.getProperty("java.home"), "../lib/tools.jar"),
                System.getenv("JAVA_HOME") == null ? null : new File(System.getenv("JAVA_HOME"), "lib/tools.jar")
        };
        for (File candidate : candidates) {
            if (candidate != null && candidate.isFile()) return candidate;
        }
        return null;
    }
}
