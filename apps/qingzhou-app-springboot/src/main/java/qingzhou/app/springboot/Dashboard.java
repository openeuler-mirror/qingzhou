package qingzhou.app.springboot;

import java.io.File;
import java.io.IOException;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

import qingzhou.api.ChartType;
import qingzhou.api.FieldType;
import qingzhou.api.action.Monitor;
import qingzhou.api.action.Show;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;

/** 首页：目标进程、产物与核心运行指标概览；未运行时仍展示 jar 静态信息。 */
@Model(code = "dashboard", order = 0, icon = "HomeFilled",
        name = {"概览", "en:Overview"}, info = {"Spring Boot 进程运行状态与核心指标", "en:Spring Boot process overview"})
public class Dashboard extends SpringBootModelBase implements Show, Monitor {

    @ModelField(name = {"运行状态", "en:Status"}, info = {"Spring Boot 进程运行与连接状态", "en:Process and attach status"}, field_type = FieldType.monitor, group = "Basic")
    public String running;
    @ModelField(name = {"统计时间", "en:Stats Time"}, info = {"监控数据采集时间", "en:Statistics generation time"}, field_type = FieldType.monitor, group = "Basic")
    public String statsTime;
    @ModelField(name = {"目标 PID", "en:PID"}, info = {"引擎探测到的目标进程号", "en:Detected process id"}, field_type = FieldType.monitor, group = "Basic")
    public String pid;
    @ModelField(name = {"启动时间", "en:Start Time"}, info = {"目标 JVM 启动时间", "en:JVM start time"}, field_type = FieldType.monitor, group = "Basic")
    public String startTime;
    @ModelField(name = {"运行时长(小时)", "en:Uptime (h)"}, info = {"目标 JVM 已运行时长", "en:JVM uptime in hours"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Basic")
    public String uptimeHours;
    @ModelField(name = {"JVM 版本", "en:JVM Version"}, info = {"目标进程使用的 JVM 名称", "en:JVM name of the target process"}, field_type = FieldType.monitor, group = "Basic")
    public String jvmName;
    @ModelField(name = {"Java 版本", "en:Java Version"}, info = {"目标进程的 java.version", "en:java.version of the target"}, field_type = FieldType.monitor, group = "Basic")
    public String javaVersion;
    @ModelField(name = {"Java Home", "en:Java Home"}, info = {"目标进程的 java.home", "en:java.home of the target"}, field_type = FieldType.monitor, group = "Basic")
    public String javaHome;
    @ModelField(name = {"Spring Profiles", "en:Spring Profiles"}, info = {"生效的 spring.profiles.active", "en:Active Spring profiles"}, field_type = FieldType.monitor, group = "Basic")
    public String springProfiles;

    @ModelField(name = {"目标 Jar", "en:Target Jar"}, info = {"引擎探测到的启动 jar 路径", "en:Detected launcher jar path"}, field_type = FieldType.monitor, group = "Artifact")
    public String path;
    @ModelField(name = {"Jar 大小(MB)", "en:Jar Size (MB)"}, info = {"启动 jar 文件大小", "en:Launcher jar size"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Artifact")
    public String jarSizeMb;
    @ModelField(name = {"Jar 修改时间", "en:Jar Modified"}, info = {"启动 jar 最后修改时间", "en:Launcher jar last modified time"}, field_type = FieldType.monitor, group = "Artifact")
    public String jarModifiedTime;
    @ModelField(name = {"Spring Boot 版本", "en:Spring Boot Version"}, info = {"取自 jar 清单 Spring-Boot-Version", "en:Spring-Boot-Version from manifest"}, field_type = FieldType.monitor, group = "Artifact")
    public String springBootVersion;
    @ModelField(name = {"启动类", "en:Start Class"}, info = {"取自 jar 清单 Start-Class", "en:Start-Class from manifest"}, field_type = FieldType.monitor, group = "Artifact")
    public String startClass;
    @ModelField(name = {"Main-Class", "en:Main-Class"}, info = {"取自 jar 清单 Main-Class", "en:Main-Class from manifest"}, field_type = FieldType.monitor, group = "Artifact")
    public String mainClass;

    @ModelField(name = {"进程 CPU(%)", "en:Process CPU (%)"}, info = {"目标进程 CPU 使用率", "en:Target process CPU usage"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.gauge, group = "Process")
    public String processCpuPercent;
    @ModelField(name = {"常驻内存(MB)", "en:RSS (MB)"}, info = {"目标进程常驻物理内存", "en:Resident physical memory"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Process")
    public String rssMb;
    @ModelField(name = {"常驻内存占比(%)", "en:RSS (%)"}, info = {"常驻内存占整机物理内存比例", "en:Resident memory ratio"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.gauge, group = "Process")
    public String rssPercent;
    @ModelField(name = {"启动命令", "en:Command Line"}, info = {"目标进程的 sun.java.command（敏感参数已脱敏）", "en:sun.java.command with secrets masked"}, field_type = FieldType.monitor, group = "Process")
    public String commandLine;
    @ModelField(name = {"JVM 参数", "en:VM Arguments"}, info = {"目标进程的 JVM 启动参数（敏感参数已脱敏）", "en:JVM input arguments with secrets masked"}, field_type = FieldType.monitor, group = "Process")
    public String vmArgs;

    @ModelField(name = {"堆已用(MB)", "en:Heap Used (MB)"}, info = {"堆内存已使用量", "en:Heap memory used"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Memory")
    public String heapUsedMb;
    @ModelField(name = {"堆上限(MB)", "en:Heap Max (MB)"}, info = {"堆内存上限，未定义时取已提交量", "en:Heap max, falls back to committed"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Memory")
    public String heapMaxMb;
    @ModelField(name = {"堆使用率(%)", "en:Heap Used (%)"}, info = {"堆使用量占上限比例", "en:Heap usage ratio"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.gauge, group = "Memory")
    public String heapUsedPercent;
    @ModelField(name = {"非堆已用(MB)", "en:Non-Heap Used (MB)"}, info = {"非堆内存已使用量", "en:Non-heap memory used"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Memory")
    public String nonHeapUsedMb;

    @ModelField(name = {"线程数", "en:Threads"}, info = {"当前线程总数", "en:Current thread count"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Thread")
    public String threadCount;
    @ModelField(name = {"峰值线程数", "en:Peak Threads"}, info = {"历史峰值线程数", "en:Peak thread count"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Thread")
    public String peakThreadCount;
    @ModelField(name = {"守护线程数", "en:Daemon Threads"}, info = {"守护线程数量", "en:Daemon thread count"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Thread")
    public String daemonThreadCount;
    @ModelField(name = {"死锁线程数", "en:Deadlocked"}, info = {"检测到的死锁线程数量", "en:Deadlocked thread count"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Thread")
    public String deadlockedThreadCount;
    @ModelField(name = {"已加载类", "en:Loaded Classes"}, info = {"当前已加载类数量", "en:Currently loaded classes"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Class")
    public String loadedClassCount;

    @ModelField(name = {"GC 次数", "en:GC Count"}, info = {"各回收器累计回收次数", "en:Total GC count"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.bar, group = "Gc")
    public String gcCount;
    @ModelField(name = {"GC 耗时(ms)", "en:GC Time (ms)"}, info = {"各回收器累计回收耗时", "en:Total GC time"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.bar, group = "Gc")
    public String gcTimeMs;

    @ModelField(name = {"系统 CPU(%)", "en:System CPU (%)"}, info = {"整机 CPU 使用率", "en:System-wide CPU usage"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.gauge, group = "Os")
    public String systemCpuPercent;
    @ModelField(name = {"打开文件数", "en:Open Files"}, info = {"进程打开的文件句柄数", "en:Open file descriptors"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.bar, group = "Os")
    public String openFileCount;
    @ModelField(name = {"文件句柄上限", "en:Max Files"}, info = {"进程文件句柄上限", "en:File descriptor limit"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.bar, group = "Os")
    public String maxFileCount;
    @ModelField(name = {"监听端口", "en:Listening Ports"}, info = {"本机 lsof 统计的 TCP 监听地址", "en:TCP listening addresses from lsof"}, field_type = FieldType.monitor, group = "Connection")
    public String listeningPorts;

    @Override
    public Map<String, String> show(String id) {
        Map<String, String> stats = new LinkedHashMap<>();
        stats.put("statsTime", DateKit.now());

        String jarPath;
        try {
            jarPath = jarPath();
        } catch (IllegalStateException e) {
            stats.put("running", "未探测到");
            return stats;
        }
        stats.put("path", jarPath);
        putJarInfo(stats, jarPath);

        Long pid = getAppContext().getDetectedPid();
        stats.put("pid", pid == null ? "" : String.valueOf(pid));
        if (pid == null) {
            stats.put("running", "未启动");
            return stats;
        }

        try {
            stats.putAll(read((server, properties, pidText) ->
                    JvmMetrics.metrics(server, properties, Long.parseLong(pidText))));
            stats.put("running", "运行中");
        } catch (SpringBootNotRunningException e) {
            stats.put("running", "未启动");
        } catch (Exception e) {
            throw new IllegalStateException("采集 Spring Boot 运行指标失败", e);
        }
        return stats;
    }

    @Override
    public Map<String, String> monitor(String id) throws Exception {
        return show(id);
    }

    private void putJarInfo(Map<String, String> stats, String jarPath) {
        File jar = new File(jarPath);
        stats.put("jarSizeMb", String.format(Locale.ROOT, "%.2f", jar.length() / 1024.0 / 1024.0));
        stats.put("jarModifiedTime", DateKit.format(new Date(jar.lastModified())));
        try (JarFile jarFile = new JarFile(jar)) {
            Manifest manifest = jarFile.getManifest();
            if (manifest == null) return;
            Attributes attributes = manifest.getMainAttributes();
            putIfText(stats, "springBootVersion", attributes.getValue("Spring-Boot-Version"));
            putIfText(stats, "startClass", attributes.getValue("Start-Class"));
            putIfText(stats, "mainClass", attributes.getValue("Main-Class"));
        } catch (IOException e) {
            // 进程仍存活但 jar 已被删除/不可读：只展示进程侧指标，不阻断首页
        }
    }

    private void putIfText(Map<String, String> stats, String key, String value) {
        if (value != null && !value.isEmpty()) stats.put(key, value);
    }
}
