package qingzhou.dto.meta;

import qingzhou.common.OsMemory;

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
    private String os;
    private int cpuCores;
    private long totalMemoryBytes;
    // 实例所在进程的 JVM 信息：同样在注册时读取并随注册报文上报，续期心跳会刷新
    private long pid;
    private String jvmVendor;
    private String jvmVersion;
    private String javaHome;
    // 实例目录（启动参数 qingzhou.instance）：实例的 apps、conf、data 都在其下，同样随注册上报、续期刷新
    private String home;

    private final List<AppMeta> appMetas = new ArrayList<>();

    /**
     * 读取本进程所在机器的系统信息：操作系统、CPU 核数、物理内存总量，以及进程号、JVM 信息与实例目录。
     * 物理内存总量经 OsMemory 读取（含平台兜底），仍拿不到时上报 0，由前端按未知处理。
     */
    public void fillSystemInfo() {
        os = System.getProperty("os.name") + " " + System.getProperty("os.version") + " " + System.getProperty("os.arch");
        cpuCores = Runtime.getRuntime().availableProcessors();
        long total = OsMemory.totalBytes();
        totalMemoryBytes = total > 0 ? total : 0;

        // JDK 8 没有 ProcessHandle：进程号取运行时名称 "<pid>@<主机名>" 里 @ 之前的部分
        String runtimeName = ManagementFactory.getRuntimeMXBean().getName();
        int at = runtimeName.indexOf('@');
        try {
            pid = Long.parseLong(at < 0 ? runtimeName : runtimeName.substring(0, at));
        } catch (NumberFormatException ignored) {
            // 运行时没按该约定给出名称：进程号未知，保持 0，由前端按未知处理
        }
        jvmVendor = System.getProperty("java.vendor");
        jvmVersion = System.getProperty("java.version");
        javaHome = System.getProperty("java.home");
        home = System.getProperty("qingzhou.instance");
    }

    /**
     * 系统信息在一个进程内不会变化，agent 只读取一次；之后重新组装实例信息时从上次读取的结果复制，不再重复读取。
     */
    public void copySystemInfo(InstanceInfo source) {
        os = source.os;
        cpuCores = source.cpuCores;
        totalMemoryBytes = source.totalMemoryBytes;
        pid = source.pid;
        jvmVendor = source.jvmVendor;
        jvmVersion = source.jvmVersion;
        javaHome = source.javaHome;
        home = source.home;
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
}
