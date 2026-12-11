package qingzhou.dto.meta;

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

    private final List<AppMeta> appMetas = new ArrayList<>();

    /**
     * 读取本进程所在机器的系统信息：操作系统、CPU 核数、物理内存总量（读不到时退回 JVM 可用的最大内存）
     */
    public void fillSystemInfo() {
        os = System.getProperty("os.name") + " " + System.getProperty("os.version") + " " + System.getProperty("os.arch");
        cpuCores = Runtime.getRuntime().availableProcessors();
        totalMemoryBytes = Runtime.getRuntime().maxMemory();
        // 物理内存总量不在 Java 标准接口里，只能经 HotSpot 扩展接口读取；
        // 方法名随 JDK 变更（JDK 14 起为 getTotalMemorySize，旧名为 getTotalPhysicalMemorySize），按运行时择优
        for (String methodName : new String[]{"getTotalMemorySize", "getTotalPhysicalMemorySize"}) {
            try {
                Object size = Class.forName("com.sun.management.OperatingSystemMXBean")
                        .getMethod(methodName).invoke(ManagementFactory.getOperatingSystemMXBean());
                totalMemoryBytes = ((Number) size).longValue();
                return;
            } catch (Exception e) {
                // 当前虚拟机不含该接口或该名称：尝试下一个
            }
        }
        // 非 HotSpot 虚拟机：保留 JVM 可用的最大内存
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
}
