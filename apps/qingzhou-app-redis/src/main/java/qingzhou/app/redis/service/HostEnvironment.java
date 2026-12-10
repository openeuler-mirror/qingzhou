package qingzhou.app.redis.service;

import java.text.SimpleDateFormat;
import java.util.*;

import qingzhou.api.ChartType;
import qingzhou.api.FieldType;
import qingzhou.api.action.Monitor;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;
import qingzhou.app.redis.RedisApp;
import qingzhou.app.redis.RedisModelBase;
import qingzhou.app.redis.util.HostInfoUtil;
import qingzhou.app.redis.util.RedisProcessInfo;

@Model(code = "hostEnvironment", icon = "Platform", menu = "redis-ops", order = 4, roles = "viewer,operator,admin",
        name = {"宿主环境", "en:Host Environment"},
        info = {"应用宿主机器的运行环境与资源概况", "en:Host machine environment and resource overview"})
public class HostEnvironment extends RedisModelBase implements Monitor {

    @ModelField(field_type = FieldType.monitor, name = {"统计时间", "en:Stats Time"},
            info = {"数据统计时间", "en:Statistics generation time"})
    public String statsTime;

    @ModelField(field_type = FieldType.monitor, name = {"操作系统", "en:OS Name"},
            info = {"操作系统名称", "en:Operating system name"})
    public String osName;

    @ModelField(field_type = FieldType.monitor, name = {"OS 版本", "en:OS Version"},
            info = {"操作系统版本", "en:Operating system version"})
    public String osVersion;

    @ModelField(field_type = FieldType.monitor, name = {"系统架构", "en:Architecture"},
            info = {"操作系统架构", "en:Operating system architecture"})
    public String osArch;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, name = {"CPU 核心数", "en:CPU Cores"},
            info = {"可用 CPU 核心数", "en:Available CPU cores"})
    public String availableProcessors;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.gauge, group = "cpu", name = {"进程 CPU 使用率(%)", "en:Process CPU Usage (%)"},
            info = {"当前进程 CPU 使用率", "en:Current process CPU usage"})
    public String cpuProcessUsage;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.gauge, group = "cpu", name = {"系统 CPU 使用率(%)", "en:System CPU Usage (%)"},
            info = {"系统整体 CPU 使用率", "en:System overall CPU usage"})
    public String cpuSystemUsage;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "memory", name = {"总物理内存(MB)", "en:Total Physical Memory (MB)"},
            info = {"系统总物理内存", "en:Total physical memory"})
    public String totalPhysicalMemory;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "memory", name = {"已用物理内存(MB)", "en:Used Physical Memory (MB)"},
            info = {"系统已用物理内存", "en:Used physical memory"})
    public String usedPhysicalMemory;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "memory", name = {"空闲物理内存(MB)", "en:Free Physical Memory (MB)"},
            info = {"系统空闲物理内存", "en:Free physical memory"})
    public String freePhysicalMemory;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "swap", name = {"总交换空间(MB)", "en:Total Swap Space (MB)"},
            info = {"系统总交换空间", "en:Total swap space"})
    public String totalSwapSpace;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "swap", name = {"空闲交换空间(MB)", "en:Free Swap Space (MB)"},
            info = {"系统空闲交换空间", "en:Free swap space"})
    public String freeSwapSpace;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.bar, group = "file", name = {"打开文件描述符数", "en:Open File Descriptors"},
            info = {"当前打开的文件描述符数量", "en:Open file descriptor count"})
    public String openFileDescriptorCount;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.bar, group = "file", name = {"最大文件描述符数", "en:Max File Descriptors"},
            info = {"文件描述符上限", "en:Max file descriptor count"})
    public String maxFileDescriptorCount;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, name = {"系统负载均值", "en:System Load Average"},
            info = {"系统 1 分钟负载均值", "en:System 1-minute load average"})
    public String systemLoadAverage;

    @ModelField(field_type = FieldType.monitor, name = {"Java 版本", "en:Java Version"},
            info = {"运行时 Java 版本", "en:Runtime Java version"})
    public String javaVersion;

    @ModelField(field_type = FieldType.monitor, name = {"进程 PID", "en:Process PID"},
            info = {"当前进程 PID", "en:Current process PID"})
    public String processPid;

    @ModelField(field_type = FieldType.monitor, name = {"主机名", "en:Hostname"},
            info = {"当前主机名", "en:Current hostname"})
    public String hostname;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.gauge, group = "redis-process",
            name = {"Redis 进程 CPU(%)", "en:Redis Process CPU (%)"},
            info = {"当前实例对应本机 Redis 进程的 CPU 使用率", "en:CPU usage of the local Redis process"})
    public String redisProcessCpu;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "redis-process",
            name = {"Redis 进程内存(MB)", "en:Redis Process RSS (MB)"},
            info = {"当前实例对应本机 Redis 进程的常驻内存", "en:RSS of the local Redis process"})
    public String redisProcessRss;

    @Override
    public Map<String, String> monitor(String id) throws Exception {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("statsTime", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()));
        data.put("osName", HostInfoUtil.getOsName());
        data.put("osVersion", HostInfoUtil.getOsVersion());
        data.put("osArch", HostInfoUtil.getOsArch());
        data.put("availableProcessors", String.valueOf(HostInfoUtil.getAvailableProcessors()));

        // 采集不到时省略 key，禁止填 -1 哨兵：监控端点会把 -1 当作真实指标导出
        double processCpu = HostInfoUtil.getProcessCpuUsage();
        if (processCpu >= 0) data.put("cpuProcessUsage", String.format("%.2f", processCpu * 100));
        double systemCpu = HostInfoUtil.getSystemCpuUsage();
        if (systemCpu >= 0) data.put("cpuSystemUsage", String.format("%.2f", systemCpu * 100));

        long totalMem = HostInfoUtil.getTotalPhysicalMemory();
        long freeMem = HostInfoUtil.getFreePhysicalMemory();
        if (totalMem >= 0) data.put("totalPhysicalMemory", String.valueOf(totalMem / (1024 * 1024)));
        if (freeMem >= 0) data.put("freePhysicalMemory", String.valueOf(freeMem / (1024 * 1024)));
        if (totalMem >= 0 && freeMem >= 0) {
            data.put("usedPhysicalMemory", String.valueOf((totalMem - freeMem) / (1024 * 1024)));
        }

        long totalSwap = HostInfoUtil.getTotalSwapSpace();
        long freeSwap = HostInfoUtil.getFreeSwapSpace();
        if (totalSwap >= 0) data.put("totalSwapSpace", String.valueOf(totalSwap / (1024 * 1024)));
        if (freeSwap >= 0) data.put("freeSwapSpace", String.valueOf(freeSwap / (1024 * 1024)));

        long openFd = HostInfoUtil.getOpenFileDescriptorCount();
        long maxFd = HostInfoUtil.getMaxFileDescriptorCount();
        if (openFd >= 0) data.put("openFileDescriptorCount", String.valueOf(openFd));
        if (maxFd >= 0) data.put("maxFileDescriptorCount", String.valueOf(maxFd));

        double load = HostInfoUtil.getSystemLoadAverage();
        if (load >= 0) data.put("systemLoadAverage", String.format("%.2f", load));
        data.put("javaVersion", HostInfoUtil.getJavaVersion());
        data.put("processPid", HostInfoUtil.getProcessPid());
        data.put("hostname", HostInfoUtil.getHostname());

        // 当前实例本机进程级指标：远程节点无 pid，直接省略
        String current = RedisApp.getCurrentInstanceName();
        Map<String, String> instance = current != null ? RedisApp.getInstances().get(current) : null;
        String pid = instance != null ? instance.getOrDefault("pid", "") : "";
        if (!pid.isEmpty()) {
            long rss = RedisProcessInfo.rss(pid);
            if (rss >= 0) data.put("redisProcessRss", String.valueOf(rss / (1024 * 1024)));
            double cpu = RedisProcessInfo.cpuPercent(pid);
            if (cpu >= 0) data.put("redisProcessCpu", String.format("%.2f", cpu));
        }

        return data;
    }
}
