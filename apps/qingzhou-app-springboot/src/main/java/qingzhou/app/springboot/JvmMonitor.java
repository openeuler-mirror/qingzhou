package qingzhou.app.springboot;

import java.util.Map;

import qingzhou.api.ChartType;
import qingzhou.api.FieldType;
import qingzhou.api.action.Monitor;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;

/**
 * JVM 详细指标：运行时、内存、线程、类加载、GC 与操作系统。
 */
@Model(code = "jvm", menu = "jvm", order = 1, icon = "Cpu",
        name = {"JVM 监控", "en:JVM Monitor"},
        info = {"目标进程的 JVM / 内存 / 线程 / GC / 系统指标", "en:JVM, memory, thread, GC and OS metrics"})
public class JvmMonitor extends SpringBootModelBase implements Monitor {

    @ModelField(name = {"统计时间", "en:Stats Time"}, info = {"监控数据采集时间", "en:Statistics generation time"}, field_type = FieldType.monitor, group = "Basic")
    public String statsTime;
    @ModelField(name = {"进程 PID", "en:PID"}, info = {"目标进程号", "en:Target process id"}, field_type = FieldType.monitor, group = "Basic")
    public String pid;
    @ModelField(name = {"启动时间", "en:Start Time"}, info = {"目标 JVM 启动时间", "en:JVM start time"}, field_type = FieldType.monitor, group = "Basic")
    public String startTime;
    @ModelField(name = {"运行时长(小时)", "en:Uptime (h)"}, info = {"目标 JVM 已运行时长", "en:JVM uptime in hours"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Basic")
    public String uptimeHours;
    @ModelField(name = {"JVM 名称", "en:JVM Name"}, info = {"JVM 实现名称", "en:JVM implementation name"}, field_type = FieldType.monitor, group = "Basic")
    public String jvmName;
    @ModelField(name = {"JVM 厂商", "en:JVM Vendor"}, info = {"JVM 厂商", "en:JVM vendor"}, field_type = FieldType.monitor, group = "Basic")
    public String jvmVendor;
    @ModelField(name = {"Java 版本", "en:Java Version"}, info = {"java.version", "en:java.version"}, field_type = FieldType.monitor, group = "Basic")
    public String javaVersion;
    @ModelField(name = {"Java Home", "en:Java Home"}, info = {"java.home", "en:java.home"}, field_type = FieldType.monitor, group = "Basic")
    public String javaHome;
    @ModelField(name = {"工作目录", "en:Working Dir"}, info = {"目标进程的 user.dir", "en:user.dir of the target"}, field_type = FieldType.monitor, group = "Basic")
    public String userDir;
    @ModelField(name = {"Spring Profiles", "en:Spring Profiles"}, info = {"生效的 spring.profiles.active", "en:Active Spring profiles"}, field_type = FieldType.monitor, group = "Basic")
    public String springProfiles;
    @ModelField(name = {"启动命令", "en:Command Line"}, info = {"sun.java.command（敏感参数已脱敏）", "en:sun.java.command with secrets masked"}, field_type = FieldType.monitor, group = "Basic")
    public String commandLine;
    @ModelField(name = {"JVM 参数", "en:VM Arguments"}, info = {"JVM 启动参数（敏感参数已脱敏）", "en:JVM input arguments with secrets masked"}, field_type = FieldType.monitor, group = "Basic")
    public String vmArgs;

    @ModelField(name = {"堆已用(MB)", "en:Heap Used (MB)"}, info = {"堆内存已使用量", "en:Heap memory used"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Memory")
    public String heapUsedMb;
    @ModelField(name = {"堆已提交(MB)", "en:Heap Committed (MB)"}, info = {"堆内存已提交量", "en:Heap memory committed"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Memory")
    public String heapCommittedMb;
    @ModelField(name = {"堆上限(MB)", "en:Heap Max (MB)"}, info = {"堆内存上限，未定义时取已提交量", "en:Heap max, falls back to committed"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Memory")
    public String heapMaxMb;
    @ModelField(name = {"堆使用率(%)", "en:Heap Used (%)"}, info = {"堆使用量占上限比例", "en:Heap usage ratio"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.gauge, group = "Memory")
    public String heapUsedPercent;
    @ModelField(name = {"非堆已用(MB)", "en:Non-Heap Used (MB)"}, info = {"非堆内存已使用量", "en:Non-heap memory used"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Memory")
    public String nonHeapUsedMb;
    @ModelField(name = {"非堆已提交(MB)", "en:Non-Heap Committed (MB)"}, info = {"非堆内存已提交量", "en:Non-heap memory committed"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Memory")
    public String nonHeapCommittedMb;
    @ModelField(name = {"非堆上限(MB)", "en:Non-Heap Max (MB)"}, info = {"非堆内存上限", "en:Non-heap memory max"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Memory")
    public String nonHeapMaxMb;
    @ModelField(name = {"待回收对象", "en:Pending Finalization"}, info = {"等待 finalize 的对象数", "en:Objects pending finalization"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Memory")
    public String pendingFinalizationCount;

    @ModelField(name = {"线程数", "en:Threads"}, info = {"当前线程总数", "en:Current thread count"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Thread")
    public String threadCount;
    @ModelField(name = {"峰值线程数", "en:Peak Threads"}, info = {"历史峰值线程数", "en:Peak thread count"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Thread")
    public String peakThreadCount;
    @ModelField(name = {"守护线程数", "en:Daemon Threads"}, info = {"守护线程数量", "en:Daemon thread count"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Thread")
    public String daemonThreadCount;
    @ModelField(name = {"累计启动线程", "en:Total Started"}, info = {"JVM 累计创建线程数", "en:Total started thread count"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Thread")
    public String totalStartedThreadCount;
    @ModelField(name = {"死锁线程数", "en:Deadlocked"}, info = {"检测到的死锁线程数量", "en:Deadlocked thread count"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Thread")
    public String deadlockedThreadCount;

    @ModelField(name = {"已加载类", "en:Loaded Classes"}, info = {"当前已加载类数量", "en:Currently loaded classes"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Class")
    public String loadedClassCount;
    @ModelField(name = {"累计加载类", "en:Total Loaded"}, info = {"JVM 累计加载类数量", "en:Total loaded class count"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Class")
    public String totalLoadedClassCount;
    @ModelField(name = {"已卸载类", "en:Unloaded Classes"}, info = {"JVM 累计卸载类数量", "en:Unloaded class count"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Class")
    public String unloadedClassCount;

    @ModelField(name = {"GC 次数", "en:GC Count"}, info = {"各回收器累计回收次数", "en:Total GC count"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.bar, group = "Gc")
    public String gcCount;
    @ModelField(name = {"GC 耗时(ms)", "en:GC Time (ms)"}, info = {"各回收器累计回收耗时", "en:Total GC time"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.bar, group = "Gc")
    public String gcTimeMs;

    @ModelField(name = {"进程 CPU(%)", "en:Process CPU (%)"}, info = {"目标进程 CPU 使用率", "en:Process CPU usage"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.gauge, group = "Os")
    public String processCpuPercent;
    @ModelField(name = {"系统 CPU(%)", "en:System CPU (%)"}, info = {"整机 CPU 使用率", "en:System-wide CPU usage"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.gauge, group = "Os")
    public String systemCpuPercent;
    @ModelField(name = {"系统负载", "en:Load Average"}, info = {"操作系统 1 分钟平均负载", "en:OS load average"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Os")
    public String systemLoadAverage;
    @ModelField(name = {"CPU 核数", "en:Processors"}, info = {"JVM 可用处理器数量", "en:Available processors"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Os")
    public String availableProcessors;
    @ModelField(name = {"物理内存总量(MB)", "en:Total Physical (MB)"}, info = {"整机物理内存总量", "en:Total physical memory"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Os")
    public String physicalTotalMb;
    @ModelField(name = {"物理内存可用(MB)", "en:Free Physical (MB)"}, info = {"操作系统可用物理内存", "en:Free physical memory"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Os")
    public String physicalFreeMb;
    @ModelField(name = {"物理内存使用率(%)", "en:Physical Used (%)"}, info = {"整机物理内存使用率", "en:Physical memory usage"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.gauge, group = "Os")
    public String physicalUsedPercent;
    @ModelField(name = {"交换区总量(MB)", "en:Swap Total (MB)"}, info = {"交换区总量", "en:Total swap space"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Os")
    public String swapTotalMb;
    @ModelField(name = {"交换区可用(MB)", "en:Swap Free (MB)"}, info = {"交换区可用量", "en:Free swap space"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Os")
    public String swapFreeMb;
    @ModelField(name = {"常驻内存(MB)", "en:RSS (MB)"}, info = {"目标进程常驻物理内存", "en:Resident physical memory"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Os")
    public String rssMb;
    @ModelField(name = {"常驻内存占比(%)", "en:RSS (%)"}, info = {"常驻内存占整机物理内存比例", "en:Resident memory ratio"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.gauge, group = "Os")
    public String rssPercent;
    @ModelField(name = {"提交虚拟内存(MB)", "en:Committed Virtual (MB)"}, info = {"进程已提交虚拟内存", "en:Committed virtual memory"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Os")
    public String committedVirtualMb;
    @ModelField(name = {"打开文件数", "en:Open Files"}, info = {"进程打开的文件句柄数", "en:Open file descriptors"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.bar, group = "Os")
    public String openFileCount;
    @ModelField(name = {"文件句柄上限", "en:Max Files"}, info = {"进程文件句柄上限", "en:File descriptor limit"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.bar, group = "Os")
    public String maxFileCount;
    @ModelField(name = {"监听端口", "en:Listening Ports"}, info = {"本机 lsof 统计的 TCP 监听地址", "en:TCP listening addresses from lsof"}, field_type = FieldType.monitor, group = "Connection")
    public String listeningPorts;

    @Override
    public Map<String, String> monitor(String id) throws Exception {
        return read((server, properties, pid) -> JvmMetrics.metrics(server, properties, Long.parseLong(pid)));
    }
}
