package qingzhou.app.jetty;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import java.util.Properties;

import javax.management.MBeanServerConnection;
import javax.management.remote.JMXConnector;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;

/**
 * 通过本地 Attach 连接运行中 Jetty 进程的平台 MBeanServer。
 * 只读取 JDK 自带的 java.lang MBean，不要求目标 Jetty 启用 jetty-jmx.xml，对目标进程零侵入。
 * JDK 8 的 attach API 只存在于 tools.jar 且不在启动 classpath 中，故用独立类加载器按需加载。
 */
final class JettyProcess {
    private static final String JETTY_MAIN = "org.eclipse.jetty.start.Main";
    private static final String JETTY_START_JAR = "start.jar";
    private static JettyProcess shared;

    private final String jettyHome;
    private final JMXConnector connector;
    private final MBeanServerConnection mBeanServer;
    private final String pid;

    interface Reader<T> {
        T read(MBeanServerConnection server, String pid) throws Exception;
    }

    /**
     * Jetty 重启会让缓存的 JMX 连接失效，此处丢弃旧连接并整体重试一次，避免重启后首次访问报错。
     * JettyNotRunningException(Error) 会穿透 catch(Exception)，直接上抛给拦截器。
     */
    static <T> T read(String jettyHome, Reader<T> reader) throws Exception {
        try {
            return readOnce(get(jettyHome), reader);
        } catch (Exception e) {
            invalidate();
            return readOnce(get(jettyHome), reader);
        }
    }

    private static <T> T readOnce(JettyProcess process, Reader<T> reader) throws Exception {
        return reader.read(process.mBeanServer, process.pid);
    }

    private static synchronized JettyProcess get(String jettyHome) throws Exception {
        if (shared != null && !shared.jettyHome.equals(jettyHome)) {
            shared.close();
            shared = null;
        }
        if (shared == null) {
            shared = new JettyProcess(jettyHome);
        }
        return shared;
    }

    private static synchronized void invalidate() {
        if (shared == null) {
            return;
        }
        shared.close();
        shared = null;
    }

    private JettyProcess(String jettyHome) throws Exception {
        this.jettyHome = jettyHome;
        Class<?> vmClass = attachClass();
        Object vm = attachJetty(vmClass, jettyHome);
        try {
            pid = (String) vmClass.getMethod("id").invoke(vm);
            String address = (String) vmClass.getMethod("startLocalManagementAgent").invoke(vm);
            connector = JMXConnectorFactory.connect(new JMXServiceURL(address), null);
            mBeanServer = connector.getMBeanServerConnection();
        } finally {
            vmClass.getMethod("detach").invoke(vm);
        }
    }

    private void close() {
        try {
            connector.close();
        } catch (Exception e) {
            // 关闭失败不影响重连
        }
    }

    /**
     * 多个 Jetty 进程并存时，以 jetty.home 与探测到的安装路径匹配，避免连错实例。
     * 部分启动方式不写 jetty.home（如直接 java -cp 启动），此时退化匹配工作目录。
     */
    private static Object attachJetty(Class<?> vmClass, String jettyHome) throws Exception {
        List<?> descriptors = (List<?>) vmClass.getMethod("list").invoke(null);
        for (Object descriptor : descriptors) {
            String displayName = (String) descriptor.getClass().getMethod("displayName").invoke(descriptor);
            if (displayName == null || !isJettyProcess(displayName)) {
                continue;
            }
            String targetPid = (String) descriptor.getClass().getMethod("id").invoke(descriptor);
            Object vm = null;
            boolean matched = false;
            try {
                vm = vmClass.getMethod("attach", String.class).invoke(null, targetPid);
                Properties props = (Properties) vmClass.getMethod("getSystemProperties").invoke(vm);
                String home = props.getProperty("jetty.home");
                matched = samePath(jettyHome, home)
                        || (home == null && samePath(jettyHome, props.getProperty("user.dir")));
                if (matched) {
                    return vm;
                }
            } catch (Exception e) {
                // 单个进程 attach 或读属性失败（权限不足、进程已退出）不应中断对其余候选的匹配
            } finally {
                if (!matched && vm != null) {
                    try {
                        vmClass.getMethod("detach").invoke(vm);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        throw new JettyNotRunningException(jettyHome);
    }

    private static boolean isJettyProcess(String displayName) {
        return displayName.contains(JETTY_START_JAR) || displayName.contains(JETTY_MAIN);
    }

    private static boolean samePath(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        try {
            return new File(left).getCanonicalFile().equals(new File(right).getCanonicalFile());
        } catch (Exception e) {
            return left.equals(right);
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
            // 多个 Jetty 实例（bundle :0/:1）各有独立类加载器，若各自新建 URLClassLoader 加载 tools.jar，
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
                throw new IllegalStateException("未找到 tools.jar，当前 Java 运行环境不是完整 JDK，无法 attach Jetty 进程：java.home="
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
}
