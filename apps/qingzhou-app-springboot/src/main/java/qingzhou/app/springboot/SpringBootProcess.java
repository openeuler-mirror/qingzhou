package qingzhou.app.springboot;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Properties;

import javax.management.MBeanServerConnection;
import javax.management.remote.JMXConnector;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;

/**
 * 通过本地 attach 连接运行中 Spring Boot 进程的平台 MBeanServer。
 * <p>
 * 引擎已探测到 jar 路径与 PID，这里按 PID 直接 attach，并用目标进程的 {@code sun.java.command} 校验其确实由该 jar 启动，
 * 防止 PID 被系统复用后连错进程。只读取 JDK 自带的 java.lang MBean 与 HotSpot 的 DiagnosticCommand，不修改目标应用的
 * 代码与配置（attach 会在目标进程内启动本地管理代理，属运行期可逆行为）。
 * <p>
 * JDK 8 的 attach API 只存在于 tools.jar 且不在启动 classpath 中，故用独立类加载器按需加载。
 */
final class SpringBootProcess {
    private static Connection shared;

    interface Reader<T> {
        T read(MBeanServerConnection server, Properties systemProperties, String pid) throws Exception;
    }

    static <T> T read(String jarPath, long pid, Reader<T> reader) throws Exception {
        Connection connection = connection(jarPath, pid);
        try {
            return readOnce(connection, reader);
        } catch (Exception e) {
            // 连接可能已随目标重启失效；只丢弃缓存，不重放本次操作——动作可能已被执行（如 GC、类直方图），
            // 重试会造成重复副作用。下次请求按最新 PID 重新 attach。
            invalidate();
            throw e;
        }
    }

    private static <T> T readOnce(Connection connection, Reader<T> reader) throws Exception {
        return reader.read(connection.server, connection.systemProperties, String.valueOf(connection.pid));
    }

    private static synchronized Connection connection(String jarPath, long pid) throws Exception {
        if (shared != null && (shared.pid != pid || !shared.jarPath.equals(jarPath))) {
            shared.close();
            shared = null;
        }
        if (shared == null) {
            shared = new Connection(jarPath, pid);
        }
        return shared;
    }

    private static synchronized void invalidate() {
        if (shared == null) return;
        shared.close();
        shared = null;
    }

    private static final class Connection {
        private final String jarPath;
        private final long pid;
        private final Properties systemProperties;
        private final JMXConnector connector;
        private final MBeanServerConnection server;

        private Connection(String jarPath, long pid) throws Exception {
            this.jarPath = jarPath;
            this.pid = pid;
            Class<?> vmClass = attachClass();
            Object vm;
            try {
                vm = vmClass.getMethod("attach", String.class).invoke(null, String.valueOf(pid));
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause();
                if (cause instanceof java.io.IOException
                        || (cause != null && "com.sun.tools.attach.AttachNotSupportedException".equals(cause.getClass().getName()))) {
                    throw new SpringBootNotRunningException(jarPath, cause);
                }
                throw new IllegalStateException("attach 目标进程失败，pid=" + pid, cause);
            }
            try {
                systemProperties = (Properties) vmClass.getMethod("getSystemProperties").invoke(vm);
                verifyTarget(jarPath);
                String address = (String) vmClass.getMethod("startLocalManagementAgent").invoke(vm);
                connector = JMXConnectorFactory.connect(new JMXServiceURL(address), null);
                server = connector.getMBeanServerConnection();
            } finally {
                try {
                    vmClass.getMethod("detach").invoke(vm);
                } catch (Exception ignored) {
                    // detach 失败不影响已建立的 JMX 连接
                }
            }
        }

        private void verifyTarget(String jarPath) {
            String command = systemProperties.getProperty("sun.java.command", "");
            String jarName = new File(jarPath).getName();
            if (!command.isEmpty() && !command.contains(jarName)) {
                // PID 已被系统复用给其他进程：命令行不含目标 jar，按未运行处理，避免连错实例
                throw new SpringBootNotRunningException(jarPath);
            }
        }

        private void close() {
            if (connector == null) return;
            try {
                connector.close();
            } catch (Exception e) {
                // 关闭失败不影响重连
            }
        }
    }

    private static Class<?> attachClass;

    private static synchronized Class<?> attachClass() throws Exception {
        if (attachClass != null) return attachClass;
        ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
        File toolsJar = toolsJar();
        if (toolsJar != null) {
            // 多个 Spring Boot 实例（bundle :0/:1）各有独立类加载器，若各自新建 URLClassLoader 加载 tools.jar，
            // 原生库 libattach 会在第二个实例加载时抛出 already loaded in another classloader。
            // 须把 tools.jar 注入系统类加载器，所有实例共享同一个 VirtualMachine 类与 libattach。
            if (systemLoader instanceof URLClassLoader) {
                java.lang.reflect.Method addURL = URLClassLoader.class.getDeclaredMethod("addURL", URL.class);
                addURL.setAccessible(true);
                addURL.invoke(systemLoader, toolsJar.toURI().toURL());
                attachClass = Class.forName("com.sun.tools.attach.VirtualMachine", true, systemLoader);
            } else {
                attachClass = Class.forName("com.sun.tools.attach.VirtualMachine", true,
                        new URLClassLoader(new URL[]{toolsJar.toURI().toURL()}, null));
            }
        } else {
            try {
                // JDK 9+ 的 attach 类在 jdk.attach 模块内，Bundle 类加载器不可见，须由系统类加载器加载
                attachClass = Class.forName("com.sun.tools.attach.VirtualMachine", true, systemLoader);
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("未找到 tools.jar，当前 Java 运行环境不是完整 JDK，无法 attach Spring Boot 进程：java.home="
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
