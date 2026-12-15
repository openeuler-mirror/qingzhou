package qingzhou.dto.meta;

import java.io.BufferedReader;
import java.io.FileReader;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;

public class InstanceInfo {
    // 续期写入与健康检查读取跨线程，须保证可见性；仅 registry 写入，不参与 JSON 收发
    private transient volatile long lastRefreshTime;
    // 仅 registry 写入（由密钥选择确定），不参与 JSON 收发
    private transient String domain;
    // 实例身份标识：agent 生成并随注册上报，中心复用为注册表键与 AAD 上下文；
    // 心跳线程写、请求线程读算 AAD，须保证可见性
    private volatile String id;

    // 每实例随机密钥：agent 生成、仅在完整注册报文（首次注册或中心丢失后补登）中上报；续期心跳不携带。
    // 用于派生每实例加密密钥（见 AgentDomainService#getInstanceCipher）；
    private String instanceSecret;

    // agent 自报的对外可达地址：仅用于反代/NAT 部署，registry 未显式开启信任时忽略
    private String host;
    private int port;
    private boolean sslEnabled;
    // 旧版 Agent 报文无此字段：空串表示无前缀，属跨版本边界契约而非进程内兜底
    private String contextPath = "";
    private String platformVersion;

    // 实例的系统信息：实例注册时从 Java 运行时读取并随注册报文上报；旧版本实例不上报时保持默认值
    private String os = "";
    private int cpuCores;
    private long totalMemoryBytes;
    // 实例所在进程的 JVM 信息：同样在注册时读取并随注册报文上报，续期心跳会刷新
    private long pid;
    private String jvmVendor = "";
    private String jvmVersion = "";
    private String javaHome = "";
    // 实例目录（启动参数 qingzhou.instance）：实例的 apps、conf、data 都在其下，同样随注册上报、续期刷新
    private String home = "";

    private final List<AppMeta> appMetas = new ArrayList<>();

    /**
     * 读取本进程所在机器的系统信息：操作系统、CPU 核数、物理内存总量，以及进程号、JVM 信息与实例目录。
     * 物理内存优先经 HotSpot 扩展接口读取，非 HotSpot 的 Linux 环境退读 /proc/meminfo，均拿不到时为 0。
     */
    public void fillSystemInfo() {
        os = System.getProperty("os.name") + " " + System.getProperty("os.version") + " " + System.getProperty("os.arch");
        cpuCores = Runtime.getRuntime().availableProcessors();
        totalMemoryBytes = getOsTotalMemoryBytes();

        // JDK 8 没有 ProcessHandle：进程号取运行时名称 "<pid>@<主机名>" 里 @ 之前的部分
        String runtimeName = ManagementFactory.getRuntimeMXBean().getName();
        int at = runtimeName.indexOf('@');
        try {
            pid = Long.parseLong(at < 0 ? runtimeName : runtimeName.substring(0, at));
        } catch (NumberFormatException ignored) {
            // 运行时没按该约定给出名称：进程号未知，保持 0，由前端按未知处理
        }
        jvmVendor = System.getProperty("java.vendor", "");
        jvmVersion = System.getProperty("java.version", "");
        javaHome = System.getProperty("java.home", "");
        home = System.getProperty("qingzhou.instance", "");
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        this.port = port;
    }

    public String getDomain() {
        return domain;
    }

    public void setDomain(String domain) {
        this.domain = domain;
    }

    public boolean isSslEnabled() {
        return sslEnabled;
    }

    public void setSslEnabled(boolean sslEnabled) {
        this.sslEnabled = sslEnabled;
    }

    public String getContextPath() {
        return contextPath;
    }

    public void setContextPath(String contextPath) {
        this.contextPath = contextPath;
    }

    public String getPlatformVersion() {
        return platformVersion;
    }

    public void setPlatformVersion(String platformVersion) {
        this.platformVersion = platformVersion;
    }

    public List<AppMeta> getAppMetas() {
        return appMetas;
    }

    public String getInstanceSecret() {
        return instanceSecret;
    }

    public void setInstanceSecret(String instanceSecret) {
        this.instanceSecret = instanceSecret;
    }

    public long getRefreshTime() {
        return lastRefreshTime;
    }

    public void refreshTime() {
        this.lastRefreshTime = System.currentTimeMillis();
    }

    public String getOs() {
        return os;
    }

    public void setOs(String os) {
        this.os = os;
    }

    public int getCpuCores() {
        return cpuCores;
    }

    public void setCpuCores(int cpuCores) {
        this.cpuCores = cpuCores;
    }

    public long getTotalMemoryBytes() {
        return totalMemoryBytes;
    }

    public void setTotalMemoryBytes(long totalMemoryBytes) {
        this.totalMemoryBytes = totalMemoryBytes;
    }

    public long getPid() {
        return pid;
    }

    public void setPid(long pid) {
        this.pid = pid;
    }

    public String getJvmVendor() {
        return jvmVendor;
    }

    public void setJvmVendor(String jvmVendor) {
        this.jvmVendor = jvmVendor;
    }

    public String getJvmVersion() {
        return jvmVersion;
    }

    public void setJvmVersion(String jvmVersion) {
        this.jvmVersion = jvmVersion;
    }

    public String getJavaHome() {
        return javaHome;
    }

    public void setJavaHome(String javaHome) {
        this.javaHome = javaHome;
    }

    public String getHome() {
        return home;
    }

    public void setHome(String home) {
        this.home = home;
    }

    private static long getOsTotalMemoryBytes() {
        // 物理内存总量不在 Java 标准接口里，只能经 HotSpot 扩展接口读取；
        // 必须用类字面量引用（而非 Class.forName），OSGi 打包时才能自动 Import com.sun.management 包，
        // 否则 bundle 运行时 loadClass 不到该包，方法在 Windows/OSGi 下会全部落空而显示"未知"
        try {
            java.lang.management.OperatingSystemMXBean osBean = ManagementFactory.getOperatingSystemMXBean();
            if (osBean instanceof com.sun.management.OperatingSystemMXBean) {
                // 直调旧名而非反射按 JDK 选名：getTotalPhysicalMemorySize 自 JDK 14 起废弃但保留为
                // 默认方法（委托 getTotalMemorySize），JDK 8 至新版运行时均在；新名在 JDK 8 编译期不存在
                return ((com.sun.management.OperatingSystemMXBean) osBean).getTotalPhysicalMemorySize();
            }
        } catch (Throwable t) {
            // 非 HotSpot 或扩展接口不可用：继续走平台兜底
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
        // 均拿不到：返回 0，由前端按未知处理
        return 0;
    }
}
