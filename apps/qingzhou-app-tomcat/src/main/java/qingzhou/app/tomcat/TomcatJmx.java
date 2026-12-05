package qingzhou.app.tomcat;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.InvocationTargetException;
import java.net.InetAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import javax.management.MBeanServerConnection;
import javax.management.ObjectName;
import javax.management.openmbean.CompositeData;
import javax.management.remote.JMXConnector;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;

/**
 * 通过本地 Attach 连接 Tomcat 进程的 MBeanServer，读取 Connector、应用、线程池等运行时信息。
 * JDK 8 的 attach API 只存在于 tools.jar 且不在启动 classpath 中，故用独立类加载器按需加载。
 */
final class TomcatJmx {
    private static TomcatJmx shared;

    private final String tomcatHome;
    private final long pid;
    private final JMXConnector connector;
    private final MBeanServerConnection mBeanServer;

    static synchronized TomcatJmx get(String tomcatHome, long pid) throws Exception {
        if (shared == null || !shared.tomcatHome.equals(tomcatHome) || shared.pid != pid) {
            if (shared != null) {
                try {
                    shared.connector.close();
                } catch (Exception e) {
                    // 关闭失败不影响重建
                }
                shared = null;
            }
            shared = new TomcatJmx(tomcatHome, pid);
        }
        return shared;
    }

    /**
     * 连接失效（如 Tomcat 重启）时丢弃缓存，下次调用重新 attach。
     */
    private static synchronized void invalidate() {
        if (shared == null) {
            return;
        }
        try {
            shared.connector.close();
        } catch (Exception e) {
            // 关闭失败不影响重连
        }
        shared = null;
    }

    interface Reader<T> {
        T read(TomcatJmx jmx) throws Exception;
    }

    /**
     * Tomcat 重启会让缓存的 JMX 连接失效，此处丢弃旧连接并整体重试一次，避免重启后首次访问报错。
     * TomcatNotRunningException(Error) 会穿透 catch(Exception)，直接上抛给拦截器。
     */
    static <T> T read(String tomcatHome, long pid, Reader<T> reader) throws Exception {
        try {
            return reader.read(get(tomcatHome, pid));
        } catch (Exception e) {
            invalidate();
            return reader.read(get(tomcatHome, pid));
        }
    }

    private TomcatJmx(String tomcatHome, long pid) throws Exception {
        this.tomcatHome = tomcatHome;
        this.pid = pid;
        Class<?> vmClass = attachClass();
        Object vm = attachTomcat(vmClass, pid, tomcatHome);
        try {
            String address = (String) vmClass.getMethod("startLocalManagementAgent").invoke(vm);
            connector = JMXConnectorFactory.connect(new JMXServiceURL(address), null);
            mBeanServer = connector.getMBeanServerConnection();
        } finally {
            vmClass.getMethod("detach").invoke(vm);
        }
    }

    List<Map<String, String>> connectors() throws Exception {
        return query("Catalina:type=Connector,*", name -> {
            Map<String, String> connector = new LinkedHashMap<>();
            connector.put("id", attribute(name, "port"));
            connector.put("protocol", attribute(name, "protocol"));
            connector.put("port", attribute(name, "port"));
            connector.put("address", attribute(name, "address"));
            connector.put("maxThreads", attribute(name, "maxThreads"));
            connector.put("minSpareThreads", attribute(name, "minSpareThreads"));
            connector.put("acceptCount", attribute(name, "acceptCount"));
            connector.put("connectionTimeout", attribute(name, "connectionTimeout"));
            connector.put("redirectPort", attribute(name, "redirectPort"));
            return connector;
        });
    }

    List<Map<String, String>> applications() throws Exception {
        return query("Catalina:j2eeType=WebModule,*", name -> {
            String contextPath = attribute(name, "path");
            Map<String, String> app = new LinkedHashMap<>();
            app.put("name", TomcatModelBase.appName(contextPath));
            app.put("contextPath", contextPath);
            app.put("docBase", attribute(name, "docBase"));
            app.put("reloadable", attribute(name, "reloadable"));
            app.put("status", attribute(name, "stateName"));
            return app;
        });
    }

    List<Map<String, String>> threadPools() throws Exception {
        return query("Catalina:type=ThreadPool,*", name -> {
            Map<String, String> pool = new LinkedHashMap<>();
            pool.put("name", ObjectName.unquote(name.getKeyProperty("name")));
            for (String field : THREAD_POOL_FIELDS) {
                pool.put(field, attribute(name, field));
            }
            return pool;
        });
    }

    // 与 TomcatThreadPool 的模型字段一一对应，仅取线程维度；连接维度由 Connector 模型负责
    private static final String[] THREAD_POOL_FIELDS = {
            "port", "maxThreads", "minSpareThreads",
            "currentThreadCount", "currentThreadsBusy", "running", "paused"};

    /**
     * 首页汇总：Server / Connector / WebModule MBean 的基础信息与数量。
     */
    Map<String, String> stats() throws Exception {
        try {
            Map<String, String> stats = new LinkedHashMap<>();
            stats.put("statsTime", DateKit.now());

            Set<ObjectName> servers = names("Catalina:type=Server,*");
            if (!servers.isEmpty()) {
                stats.put("serverInfo", attribute(servers.iterator().next(), "serverInfo"));
            }
            stats.put("connectorCount", String.valueOf(names("Catalina:type=Connector,*").size()));
            stats.put("applicationCount", String.valueOf(names("Catalina:j2eeType=WebModule,*").size()));
            return stats;
        } catch (Exception e) {
            invalidate();
            throw e;
        }
    }

    /**
     * JVM 级指标（目标 Tomcat 进程的 java.lang 域），供 jvm 模型使用。
     */
    Map<String, String> jvmStats() throws Exception {
        Map<String, String> stats = new LinkedHashMap<>();
        stats.put("statsTime", DateKit.now());
        addJvmStats(stats);
        return stats;
    }

    /**
     * 系统级指标（目标进程与操作系统资源），供 system 模型使用。
     */
    Map<String, String> systemStats() throws Exception {
        Map<String, String> stats = new LinkedHashMap<>();
        stats.put("statsTime", DateKit.now());
        addProcessStats(stats);
        return stats;
    }

    /**
     * JVM 指标取自目标 JVM 自带的 java.lang MBean（内存、CPU、线程、GC、运行时长）。
     */
    private void addJvmStats(Map<String, String> stats) throws Exception {
        ObjectName memory = new ObjectName("java.lang:type=Memory");
        long heapUsed = compositeNumber(memory, "HeapMemoryUsage", "used");
        long heapMax = compositeNumber(memory, "HeapMemoryUsage", "max");
        if (heapMax <= 0) { // MBean 契约：max 为 -1 表示上限未定义，退化为已提交内存
            heapMax = compositeNumber(memory, "HeapMemoryUsage", "committed");
        }
        stats.put("heapUsedMb", mb(heapUsed));
        stats.put("heapMaxMb", mb(heapMax));
        // 保留两位小数：堆占用常低于 1%，取整会恒显 0，仪表图无法反映真实水位
        stats.put("heapUsedPercent", heapMax == 0 ? "0" : String.format("%.2f", heapUsed * 100.0 / heapMax));
        stats.put("nonHeapUsedMb", mb(compositeNumber(memory, "NonHeapMemoryUsage", "used")));

        ObjectName os = new ObjectName("java.lang:type=OperatingSystem");
        stats.put("processCpuPercent", percent(os, "ProcessCpuLoad"));

        ObjectName threading = new ObjectName("java.lang:type=Threading");
        stats.put("jvmThreadCount", String.valueOf(number(threading, "ThreadCount")));

        long gcCount = 0, gcTime = 0;
        for (ObjectName name : names("java.lang:type=GarbageCollector,*")) {
            gcCount += number(name, "CollectionCount");
            gcTime += number(name, "CollectionTime");
        }
        stats.put("gcCount", String.valueOf(gcCount));
        stats.put("gcTimeMs", String.valueOf(gcTime));

        stats.put("loadedClassCount", String.valueOf(number(new ObjectName("java.lang:type=ClassLoading"), "LoadedClassCount")));
        stats.put("uptimeHours", String.format("%.1f",
                number(new ObjectName("java.lang:type=Runtime"), "Uptime") / 3600000.0));
    }

    /**
     * 进程级指标：PID、启动时间、常驻内存、文件句柄与 JVM 参数，便于排查进程层面问题。
     */
    private void addProcessStats(Map<String, String> stats) throws Exception {
        stats.put("pid", String.valueOf(pid));
        ObjectName runtime = new ObjectName("java.lang:type=Runtime");
        stats.put("startTime", DateKit.format(new Date(number(runtime, "StartTime"))));
        stats.put("jvmName", attribute(runtime, "VmName") + " " + attribute(runtime, "VmVersion"));
        stats.put("vmArgs", String.join(" ", (String[]) mBeanServer.getAttribute(runtime, "InputArguments")));

        ObjectName os = new ObjectName("java.lang:type=OperatingSystem");
        long rssKb = rssKb();
        long totalBytes = number(os, "TotalPhysicalMemorySize");
        stats.put("rssMb", String.format("%.2f", rssKb / 1024.0));
        stats.put("rssPercent", totalBytes == 0 ? "0" : String.format("%.2f", rssKb * 1024.0 * 100 / totalBytes));
        stats.put("systemCpuPercent", percent(os, "SystemCpuLoad"));
        stats.put("physicalTotalMb", mb(totalBytes));
        stats.put("physicalFreeMb", mb(number(os, "FreePhysicalMemorySize")));
        stats.put("openFileCount", String.valueOf(number(os, "OpenFileDescriptorCount")));
        stats.put("maxFileCount", String.valueOf(number(os, "MaxFileDescriptorCount")));
    }

    /**
     * 常驻内存 JDK 未暴露，按操作系统 ps 读取；Windows 等无 ps 的平台返回 0（契约适配）。
     */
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

    /**
     * JVM CPU 负载返回 0.0~1.0，-1 表示当前平台不可用。
     * 保留两位小数：进程空闲时负载常低于 1%，取整会恒为 0，无法反映真实占用。
     */
    private String percent(ObjectName name, String attribute) throws Exception {
        Object value = mBeanServer.getAttribute(name, attribute);
        double load = value instanceof Number ? ((Number) value).doubleValue() : -1;
        return load < 0 ? "-1" : String.format("%.2f", load * 100);
    }

    /**
     * 单个 Connector 的监控项：连接数取自同端口 ThreadPool，流量与耗时取自同名 GlobalRequestProcessor。
     */
    Map<String, String> connectorStats(String port) throws Exception {
        try {
            String handler = null;
            String connections = "0", keepAlive = "0";
            for (ObjectName name : names("Catalina:type=ThreadPool,*")) {
                if (!port.equals(attribute(name, "port"))) {
                    continue;
                }
                handler = ObjectName.unquote(name.getKeyProperty("name"));
                connections = attribute(name, "connectionCount");
                keepAlive = attribute(name, "keepAliveCount");
                break;
            }

            long requests = 0, errors = 0, sent = 0, received = 0, processing = 0, maxTime = 0;
            ObjectName processor = handler == null ? null
                    : new ObjectName("Catalina:type=GlobalRequestProcessor,name=" + ObjectName.quote(handler));
            if (processor != null && mBeanServer.isRegistered(processor)) {
                requests = number(processor, "requestCount");
                errors = number(processor, "errorCount");
                sent = number(processor, "bytesSent");
                received = number(processor, "bytesReceived");
                processing = number(processor, "processingTime");
                maxTime = number(processor, "maxTime");
            }

            Map<String, String> stats = new LinkedHashMap<>();
            stats.put("statsTime", DateKit.now());
            stats.put("requestCount", String.valueOf(requests));
            stats.put("errorCount", String.valueOf(errors));
            stats.put("bytesSent", mb(sent));
            stats.put("bytesReceived", mb(received));
            stats.put("liveConnections", connections);
            stats.put("keepAliveConnections", keepAlive);
            stats.put("avgProcessingTime", String.valueOf(requests == 0 ? 0 : processing / requests));
            stats.put("maxProcessingTime", String.valueOf(maxTime));
            return stats;
        } catch (Exception e) {
            invalidate();
            throw e;
        }
    }

    /**
     * 线程池监视：线程容量与负载，取自 ThreadPool MBean。
     */
    Map<String, String> threadPoolStats(String poolName) throws Exception {
        try {
            ObjectName target = null;
            for (ObjectName name : names("Catalina:type=ThreadPool,*")) {
                if (poolName.equals(ObjectName.unquote(name.getKeyProperty("name")))) {
                    target = name;
                    break;
                }
            }
            if (target == null) {
                throw new IllegalStateException("运行中的 Tomcat 未找到线程池: " + poolName);
            }
            long threads = number(target, "currentThreadCount");
            long busy = number(target, "currentThreadsBusy");
            long maxThreads = number(target, "maxThreads");
            Map<String, String> stats = new LinkedHashMap<>();
            stats.put("statsTime", DateKit.now());
            stats.put("threadCount", String.valueOf(threads));
            stats.put("busyThreads", String.valueOf(busy));
            stats.put("idleThreads", String.valueOf(threads - busy));
            stats.put("busyPercent", String.valueOf(maxThreads == 0 ? 0 : busy * 100 / maxThreads));
            return stats;
        } catch (Exception e) {
            invalidate();
            throw e;
        }
    }

    /**
     * 应用监视：请求量、耗时与会话，取自 WebModule 与同上下文 Manager MBean。
     */
    Map<String, String> applicationStats(String appName) throws Exception {
        try {
            for (ObjectName name : names("Catalina:j2eeType=WebModule,*")) {
                String contextPath = attribute(name, "path");
                if (!TomcatModelBase.appName(contextPath).equals(appName)) {
                    continue;
                }
                long requests = number(name, "requestCount");
                Map<String, String> stats = new LinkedHashMap<>();
                stats.put("statsTime", DateKit.now());
                stats.put("requestCount", String.valueOf(requests));
                stats.put("errorCount", String.valueOf(number(name, "errorCount")));
                stats.put("avgProcessingTime", String.valueOf(requests == 0 ? 0 : number(name, "processingTime") / requests));
                stats.put("maxProcessingTime", String.valueOf(number(name, "maxTime")));
                // Tomcat 无请求时 minTime 为 Long.MAX_VALUE，不能直接展示
                stats.put("minProcessingTime", String.valueOf(requests == 0 ? 0 : number(name, "minTime")));
                stats.put("activeSessions", String.valueOf(activeSessions(contextPath)));
                stats.put("stateName", attribute(name, "stateName"));
                return stats;
            }
            throw new IllegalStateException("运行中的 Tomcat 未找到应用: " + appName);
        } catch (Exception e) {
            invalidate();
            throw e;
        }
    }

    private long activeSessions(String contextPath) throws Exception {
        long sessions = 0;
        for (ObjectName name : names("Catalina:type=Manager,*")) {
            if (contextPath.equals(attribute(name, "path"))) {
                sessions += number(name, "activeSessions");
            }
        }
        return sessions;
    }

    private Set<ObjectName> names(String pattern) throws Exception {
        return mBeanServer.queryNames(new ObjectName(pattern), null);
    }

    private long number(ObjectName name, String attribute) {
        String value = attribute(name, attribute);
        return value.isEmpty() ? 0 : Long.parseLong(value);
    }

    private static String mb(long bytes) {
        return String.format("%.2f", bytes / 1024.0 / 1024.0);
    }

    private List<Map<String, String>> query(String pattern, RowBuilder builder) throws Exception {
        try {
            List<Map<String, String>> result = new ArrayList<>();
            for (ObjectName name : mBeanServer.queryNames(new ObjectName(pattern), null)) {
                result.add(builder.build(name));
            }
            return result;
        } catch (Exception e) {
            invalidate();
            throw e;
        }
    }

    private interface RowBuilder {
        Map<String, String> build(ObjectName name);
    }

    /**
     * Tomcat 各版本暴露的 MBean 属性集合不同，缺失属性按空值展示。
     */
    private String attribute(ObjectName name, String attribute) {
        try {
            Object value = mBeanServer.getAttribute(name, attribute);
            if (value == null) {
                return "";
            }
            // Connector 的 address 属性是 InetAddress，直接 toString 会带 "/" 前缀
            return value instanceof InetAddress ? ((InetAddress) value).getHostAddress() : String.valueOf(value);
        } catch (Exception e) {
            return "";
        }
    }

    private static Class<?> attachClass;

    private static synchronized Class<?> attachClass() throws Exception {
        if (attachClass != null) {
            return attachClass;
        }
        ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
        File toolsJar = toolsJar();
        if (toolsJar != null) {
            // 多个 Tomcat 实例（bundle :0/:1）各有独立类加载器，若各自新建 URLClassLoader 加载 tools.jar，
            // 原生库 libattach 会在第二个实例加载时抛出 already loaded in another classloader。
            // 须把 tools.jar 注入系统类加载器，所有实例共享同一个 VirtualMachine 类与 libattach。
            if (systemLoader instanceof URLClassLoader) {
                java.lang.reflect.Method addURL = URLClassLoader.class.getDeclaredMethod("addURL", URL.class);
                addURL.setAccessible(true);
                addURL.invoke(systemLoader, toolsJar.toURI().toURL());
                attachClass = Class.forName("com.sun.tools.attach.VirtualMachine", true, systemLoader);
            } else {
                // 系统类加载器非 URLClassLoader（自定义 launcher / 服务包装器），退回独立 loader
                attachClass = Class.forName("com.sun.tools.attach.VirtualMachine", true,
                        new URLClassLoader(new URL[]{toolsJar.toURI().toURL()}, null));
            }
        } else {
            try {
                // JDK 9+ 的 attach 类在 jdk.attach 模块内，Bundle 类加载器不可见，须由系统类加载器加载
                attachClass = Class.forName("com.sun.tools.attach.VirtualMachine", true, systemLoader);
            } catch (ClassNotFoundException e) {
                // JDK 8 的 attach 类只存在于 tools.jar，缺失说明当前是 JRE（或精简 JDK），无法 attach
                throw new IllegalStateException("未找到 tools.jar，当前 Java 运行环境不是完整 JDK，无法 attach Tomcat 进程：java.home="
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
            if (candidate != null && candidate.isFile()) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 按探测 PID attach，并核对 catalina.home 与探测安装路径一致，防止 PID 复用后连错实例。
     */
    private Object attachTomcat(Class<?> vmClass, long pid, String tomcatHome) throws Exception {
        Object vm;
        try {
            vm = vmClass.getMethod("attach", String.class).invoke(null, String.valueOf(pid));
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException
                    || (cause != null && "com.sun.tools.attach.AttachNotSupportedException".equals(cause.getClass().getName()))) {
                throw new TomcatNotRunningException(tomcatHome);
            }
            throw new IllegalStateException("attach 目标进程失败，pid=" + pid, cause);
        }
        boolean keep = false;
        try {
            Properties props = (Properties) vmClass.getMethod("getSystemProperties").invoke(vm);
            if (!samePath(tomcatHome, props.getProperty("catalina.home"))) {
                throw new TomcatNotRunningException(tomcatHome);
            }
            keep = true;
            return vm;
        } finally {
            if (!keep) {
                try {
                    vmClass.getMethod("detach").invoke(vm);
                } catch (Exception ignored) {
                    // 关闭失败不影响原异常上抛
                }
            }
        }
    }

    private static boolean samePath(String left, String right) {
        try {
            return new File(left).getCanonicalFile().equals(new File(right).getCanonicalFile());
        } catch (Exception e) {
            return left.equals(right);
        }
    }
}
