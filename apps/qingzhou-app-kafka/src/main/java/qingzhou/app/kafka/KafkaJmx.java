package qingzhou.app.kafka;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.InvocationTargetException;
import java.net.InetAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;

import javax.management.MBeanServerConnection;
import javax.management.ObjectName;
import javax.management.openmbean.CompositeData;
import javax.management.remote.JMXConnector;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;

/**
 * 通过本地 attach 连接运行中 Kafka Broker 的平台 MBeanServer，读取 Broker、主题、分区与请求指标。
 * <p>
 * Kafka 的 JmxReporter 默认把指标注册到平台 MBeanServer（Kafka 2.x/3.x 由 auto.include.jmx.reporter 默认开启，
 * Kafka 4.x 的 metric.reporters 默认即为 JmxReporter），因此无需预先开启远程 JMX 端口即可本地采集。
 * JDK 8 的 attach API 只存在于 tools.jar 且不在启动 classpath 中，故用独立类加载器按需加载。
 */
final class KafkaJmx {
    private static KafkaJmx shared;

    private final String kafkaHome;
    private final long pid;
    private final JMXConnector connector;
    private final MBeanServerConnection mBeanServer;

    static synchronized KafkaJmx get(String kafkaHome, long pid) throws Exception {
        if (shared == null || !shared.kafkaHome.equals(kafkaHome) || shared.pid != pid) {
            if (shared != null) {
                shared.close();
            }
            shared = new KafkaJmx(kafkaHome, pid);
        }
        return shared;
    }

    /**
     * 连接失效（如 Broker 重启）时丢弃缓存，下次调用重新 attach。
     */
    private static synchronized void invalidate() {
        if (shared == null) {
            return;
        }
        shared.close();
        shared = null;
    }

    interface Reader<T> {
        T read(KafkaJmx jmx) throws Exception;
    }

    /**
     * Broker 重启会让缓存的 JMX 连接失效，此处丢弃旧连接并整体重试一次，避免重启后首次访问报错。
     * KafkaNotRunningException(Error) 会穿透 catch(Exception)，直接上抛给拦截器。
     */
    static <T> T read(String kafkaHome, long pid, Reader<T> reader) throws Exception {
        try {
            return reader.read(get(kafkaHome, pid));
        } catch (Exception e) {
            invalidate();
            return reader.read(get(kafkaHome, pid));
        }
    }

    private KafkaJmx(String kafkaHome, long pid) throws Exception {
        this.kafkaHome = kafkaHome;
        this.pid = pid;
        Class<?> vmClass = attachClass();
        Object vm = attachKafka(vmClass, pid);
        try {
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
        if (connector == null) {
            return;
        }
        try {
            connector.close();
        } catch (Exception e) {
            // 关闭失败不影响重连
        }
    }

    /**
     * 首页汇总：版本、Broker 标识与集群健康的基础指标。
     */
    Map<String, String> stats() throws Exception {
        try {
            Map<String, String> stats = new LinkedHashMap<>();
            stats.put("statsTime", DateKit.now());

            ObjectName appInfo = find("kafka.server:type=app-info,id=*");
            if (appInfo != null) {
                putIfPresent(stats, "version", attribute(appInfo, "Version"));
                putIfPresent(stats, "brokerId", key(appInfo, "id"));
            }
            putIfPresent(stats, "clusterId", gauge("kafka.server:type=KafkaServer,name=ClusterId"));
            putIfPresent(stats, "brokerState", brokerState(gauge("kafka.server:type=KafkaServer,name=BrokerState")));
            stats.put("topicCount", String.valueOf(topics().size()));
            putIfPresent(stats, "partitionCount", gauge("kafka.server:type=ReplicaManager,name=PartitionCount"));
            putIfPresent(stats, "underReplicatedPartitions",
                    gauge("kafka.server:type=ReplicaManager,name=UnderReplicatedPartitions"));
            putIfPresent(stats, "offlinePartitionsCount",
                    gauge("kafka.controller:type=KafkaController,name=OfflinePartitionsCount"));
            putIfPresent(stats, "activeControllerCount",
                    gauge("kafka.controller:type=KafkaController,name=ActiveControllerCount"));
            putIfPresent(stats, "messagesInPerSec", rate("kafka.server:type=BrokerTopicMetrics,name=MessagesInPerSec"));
            return stats;
        } catch (Exception e) {
            invalidate();
            throw e;
        }
    }

    /**
     * JVM 级指标（目标 Broker 进程的 java.lang 域），供 jvm 模型使用。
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
     * 本 Broker 承载的主题：分区数、磁盘占用与流量。内部主题（{@code __} 前缀）不在管控列表展示。
     */
    List<Map<String, String>> topics() throws Exception {
        try {
            Map<String, Map<String, String>> rows = new TreeMap<>();
            for (ObjectName name : names("kafka.log:type=Log,name=Size,topic=*,partition=*")) {
                String topic = key(name, "topic");
                if (isInternal(topic)) {
                    continue;
                }
                Map<String, String> row = rows.computeIfAbsent(topic, KafkaJmx::newTopicRow);
                row.put("partitionCount", String.valueOf(Integer.parseInt(row.get("partitionCount")) + 1));
                row.put("sizeMb", mb(sizeBytes(row.get("sizeMb")) + number(name, "Value")));
            }

            for (ObjectName name : names("kafka.server:type=BrokerTopicMetrics,name=MessagesInPerSec,topic=*")) {
                String topic = key(name, "topic");
                if (!isInternal(topic)) {
                    Map<String, String> row = rows.computeIfAbsent(topic, KafkaJmx::newTopicRow);
                    row.put("messagesTotal", String.valueOf(count(name)));
                    putIfPresent(row, "messagesInPerSec", rate(name));
                }
            }
            for (ObjectName name : names("kafka.server:type=BrokerTopicMetrics,name=BytesInPerSec,topic=*")) {
                String topic = key(name, "topic");
                if (!isInternal(topic)) {
                    putIfPresent(rows.computeIfAbsent(topic, KafkaJmx::newTopicRow), "bytesInPerSec", mbRate(name));
                }
            }
            for (ObjectName name : names("kafka.server:type=BrokerTopicMetrics,name=BytesOutPerSec,topic=*")) {
                String topic = key(name, "topic");
                if (!isInternal(topic)) {
                    putIfPresent(rows.computeIfAbsent(topic, KafkaJmx::newTopicRow), "bytesOutPerSec", mbRate(name));
                }
            }
            return new ArrayList<>(rows.values());
        } catch (Exception e) {
            invalidate();
            throw e;
        }
    }

    private static Map<String, String> newTopicRow(String topic) {
        Map<String, String> row = new LinkedHashMap<>();
        row.put("name", topic);
        row.put("partitionCount", "0");
        row.put("sizeMb", "0.00");
        row.put("messagesTotal", "0");
        row.put("messagesInPerSec", "0.00");
        row.put("bytesInPerSec", "0.00");
        row.put("bytesOutPerSec", "0.00");
        return row;
    }

    /**
     * 单个主题的实时指标：本 Broker 上的分区与磁盘占用，加上该主题的收发流量。
     */
    Map<String, String> topicStats(String topic) throws Exception {
        try {
            long partitions = 0;
            double sizeBytes = 0;
            for (ObjectName name : names("kafka.log:type=Log,name=Size,topic=*,partition=*")) {
                if (topic.equals(key(name, "topic"))) {
                    partitions++;
                    sizeBytes += number(name, "Value");
                }
            }

            Map<String, String> stats = new LinkedHashMap<>();
            stats.put("statsTime", DateKit.now());
            stats.put("partitions", String.valueOf(partitions));
            stats.put("hostedSizeMb", mb(sizeBytes));
            putIfPresent(stats, "msgRate", topicMetric(topic, "MessagesInPerSec", false));
            putIfPresent(stats, "msgTotal", topicMetric(topic, "MessagesInPerSec", true));
            putIfPresent(stats, "bytesInRate", topicMetric(topic, "BytesInPerSec", false));
            putIfPresent(stats, "bytesOutRate", topicMetric(topic, "BytesOutPerSec", false));
            putIfPresent(stats, "bytesInTotal", topicMetric(topic, "BytesInPerSec", true));
            putIfPresent(stats, "bytesOutTotal", topicMetric(topic, "BytesOutPerSec", true));
            return stats;
        } catch (Exception e) {
            invalidate();
            throw e;
        }
    }

    /**
     * 主题级指标：{@code total} 为累计量，{@code false} 为最近一分钟速率；
     * 字节类指标统一换算为 MB（速率为 MB/秒，累计量为其总量）。
     */
    private String topicMetric(String topic, String metric, boolean total) throws Exception {
        for (ObjectName name : names("kafka.server:type=BrokerTopicMetrics,name=" + metric + ",topic=*")) {
            if (!topic.equals(key(name, "topic"))) {
                continue;
            }
            if (total) {
                long count = count(name);
                return "MessagesInPerSec".equals(metric) ? String.valueOf(count) : mb(count);
            }
            return "BytesInPerSec".equals(metric) || "BytesOutPerSec".equals(metric)
                    ? mbRate(name) : rate(name);
        }
        return null;
    }

    /**
     * 本 Broker 承载的分区日志：起止偏移、磁盘占用与日志段数。
     */
    List<Map<String, String>> partitions() throws Exception {
        try {
            Map<String, Map<String, String>> rows = new TreeMap<>();
            collectLogMetric(rows, "Size", "sizeMb", true);
            collectLogMetric(rows, "LogStartOffset", "startOffset", false);
            collectLogMetric(rows, "LogEndOffset", "endOffset", false);
            collectLogMetric(rows, "NumLogSegments", "segments", false);

            List<Map<String, String>> result = new ArrayList<>(rows.values());
            result.sort(Comparator.comparing((Map<String, String> row) -> row.get("topic"))
                    .thenComparingInt(row -> Integer.parseInt(row.get("partition"))));
            return result;
        } catch (Exception e) {
            invalidate();
            throw e;
        }
    }

    private void collectLogMetric(Map<String, Map<String, String>> rows, String metric, String field, boolean isBytes)
            throws Exception {
        for (ObjectName name : names("kafka.log:type=Log,name=" + metric + ",topic=*,partition=*")) {
            String topic = key(name, "topic");
            if (isInternal(topic)) {
                continue;
            }
            String partition = key(name, "partition");
            String id = topic + "-" + partition;
            Map<String, String> row = rows.computeIfAbsent(id, key -> newPartitionRow(id, topic, partition));
            // Log 域各指标均为 Gauge，取值统一走 Value 属性
            row.put(field, isBytes ? mb(number(name, "Value")) : String.valueOf((long) number(name, "Value")));
        }
    }

    private static Map<String, String> newPartitionRow(String id, String topic, String partition) {
        Map<String, String> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("topic", topic);
        row.put("partition", partition);
        row.put("startOffset", "0");
        row.put("endOffset", "0");
        row.put("sizeMb", "0.00");
        row.put("segments", "0");
        return row;
    }

    Map<String, String> partitionStats(String id) throws Exception {
        for (Map<String, String> row : partitions()) {
            if (id.equals(row.get("id"))) {
                Map<String, String> stats = new LinkedHashMap<>();
                stats.put("statsTime", DateKit.now());
                stats.put("startOffset", row.get("startOffset"));
                stats.put("endOffset", row.get("endOffset"));
                stats.put("sizeMb", row.get("sizeMb"));
                stats.put("segments", row.get("segments"));
                return stats;
            }
        }
        return null;
    }

    /**
     * 请求维度指标：按请求类型汇总累计请求数、平均耗时与 P99 耗时。
     */
    List<Map<String, String>> requests() throws Exception {
        try {
            Map<String, Map<String, String>> rows = new TreeMap<>();
            // 累计请求数取 TotalTimeMs 的 Count：该 MBean 对每种请求稳定存在；
            // ErrorsPerSec 只在产生错误码时注册，不能用作请求总量的来源
            for (ObjectName name : names("kafka.network:type=RequestMetrics,name=ErrorsPerSec,request=*,error=*")) {
                if ("NONE".equals(key(name, "error"))) {
                    continue;
                }
                Map<String, String> row = rows.computeIfAbsent(key(name, "request"), KafkaJmx::newRequestRow);
                row.put("requestErrors", String.valueOf(Long.parseLong(row.get("requestErrors")) + count(name)));
            }

            Map<String, Long> totalCount = new TreeMap<>();
            Map<String, Double> weightedSum = new TreeMap<>();
            Map<String, Double> maxP99 = new TreeMap<>();
            Map<String, Double> maxTime = new TreeMap<>();
            for (ObjectName name : names("kafka.network:type=RequestMetrics,name=TotalTimeMs,request=*")) {
                String request = key(name, "request");
                long count = count(name);
                double mean = number(name, "Mean");
                double p99 = number(name, "99thPercentile");
                Map<String, String> row = rows.computeIfAbsent(request, KafkaJmx::newRequestRow);
                row.put("requestTotal", String.valueOf(Long.parseLong(row.get("requestTotal")) + count));
                totalCount.merge(request, count, Long::sum);
                if (count > 0 && !Double.isNaN(mean)) {
                    weightedSum.merge(request, mean * count, Double::sum);
                }
                maxP99.merge(request, p99, Math::max);
                maxTime.merge(request, number(name, "Max"), Math::max);
            }
            for (Map.Entry<String, Long> entry : totalCount.entrySet()) {
                Map<String, String> row = rows.computeIfAbsent(entry.getKey(), KafkaJmx::newRequestRow);
                long count = entry.getValue();
                row.put("avgLatencyMs", count == 0 ? "0.00" : fmt(weightedSum.getOrDefault(entry.getKey(), 0.0) / count));
                row.put("p99LatencyMs", fmt(maxP99.getOrDefault(entry.getKey(), 0.0)));
                row.put("maxLatencyMs", fmt(maxTime.getOrDefault(entry.getKey(), 0.0)));
            }
            return new ArrayList<>(rows.values());
        } catch (Exception e) {
            invalidate();
            throw e;
        }
    }

    private static Map<String, String> newRequestRow(String request) {
        Map<String, String> row = new LinkedHashMap<>();
        row.put("request", request);
        row.put("requestTotal", "0");
        row.put("requestErrors", "0");
        row.put("avgLatencyMs", "0.00");
        row.put("p99LatencyMs", "0.00");
        row.put("maxLatencyMs", "0.00");
        return row;
    }

    Map<String, String> requestStats(String request) throws Exception {
        try {
            Map<String, String> stats = new LinkedHashMap<>();
            stats.put("statsTime", DateKit.now());
            double rate = 0;
            for (ObjectName name : names("kafka.network:type=RequestMetrics,name=RequestsPerSec,request=*")) {
                if (request.equals(key(name, "request"))) {
                    double value = number(name, "OneMinuteRate");
                    if (!Double.isNaN(value)) {
                        rate += value;
                    }
                }
            }
            stats.put("requestRate", fmt(rate));

            double errorRate = 0;
            for (ObjectName name : names("kafka.network:type=RequestMetrics,name=ErrorsPerSec,request=*,error=*")) {
                if (request.equals(key(name, "request")) && !"NONE".equals(key(name, "error"))) {
                    double value = number(name, "OneMinuteRate");
                    if (!Double.isNaN(value)) {
                        errorRate += value;
                    }
                }
            }
            stats.put("errorRate", fmt(errorRate));

            long timeCount = 0;
            double weightedSum = 0, p99 = 0, max = 0;
            for (ObjectName name : names("kafka.network:type=RequestMetrics,name=TotalTimeMs,request=*")) {
                if (!request.equals(key(name, "request"))) {
                    continue;
                }
                long count = count(name);
                double mean = number(name, "Mean");
                if (count > 0 && !Double.isNaN(mean)) {
                    timeCount += count;
                    weightedSum += mean * count;
                }
                p99 = Math.max(p99, number(name, "99thPercentile"));
                max = Math.max(max, number(name, "Max"));
            }
            stats.put("totalRequests", String.valueOf(timeCount));
            stats.put("avgMs", timeCount == 0 ? "0.00" : fmt(weightedSum / timeCount));
            stats.put("p99Ms", fmt(p99));
            stats.put("maxMs", fmt(max));
            return stats;
        } catch (Exception e) {
            invalidate();
            throw e;
        }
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
        stats.put("physicalFreeMb", mb(number(os, "FreePhysicalMemorySize")));
        stats.put("openFileCount", whole(os, "OpenFileDescriptorCount"));
        stats.put("maxFileCount", whole(os, "MaxFileDescriptorCount"));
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
     * JVM CPU 负载返回 0.0~1.0，-1 表示当前平台不可用，此时不输出该指标。
     */
    private String percent(ObjectName name, String attribute) throws Exception {
        Object value = mBeanServer.getAttribute(name, attribute);
        double load = value instanceof Number ? ((Number) value).doubleValue() : -1;
        return load < 0 ? null : String.format(Locale.ROOT, "%.2f", load * 100);
    }

    private Set<ObjectName> names(String pattern) throws Exception {
        return mBeanServer.queryNames(new ObjectName(pattern), null);
    }

    private ObjectName find(String pattern) throws Exception {
        for (ObjectName name : names(pattern)) {
            return name;
        }
        return null;
    }

    /**
     * 取 Gauge 型 MBean 的 Value；MBean 不存在时返回 null。
     */
    private String gauge(String pattern) throws Exception {
        ObjectName name = find(pattern);
        return name == null ? null : attribute(name, "Value");
    }

    private String rate(String pattern) throws Exception {
        ObjectName name = find(pattern);
        return name == null ? null : rate(name);
    }

    private String rate(ObjectName name) throws Exception {
        double value = number(name, "OneMinuteRate");
        if (Double.isNaN(value)) {
            value = number(name, "MeanRate");
        }
        return Double.isNaN(value) ? null : fmt(value);
    }

    /** 字节速率换算为 MB/秒。 */
    private String mbRate(ObjectName name) throws Exception {
        String rate = rate(name);
        return rate == null ? null : fmt(Double.parseDouble(rate) / 1024.0 / 1024.0);
    }

    private long count(ObjectName name) throws Exception {
        return (long) number(name, "Count");
    }

    private String whole(ObjectName name, String attribute) throws Exception {
        return String.valueOf((long) number(name, attribute));
    }

    private String attribute(ObjectName name, String attribute) throws Exception {
        Object value = mBeanServer.getAttribute(name, attribute);
        if (value == null) {
            return "";
        }
        // 个别属性（如监听地址）返回 InetAddress，统一取主机地址而非 toString 的 "/" 前缀形式
        return value instanceof InetAddress ? ((InetAddress) value).getHostAddress() : String.valueOf(value);
    }

    private double number(ObjectName name, String attribute) throws Exception {
        Object value = mBeanServer.getAttribute(name, attribute);
        if (value instanceof Number) {
            return ((Number) value).doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    private static String key(ObjectName name, String key) {
        String value = name.getKeyProperty(key);
        return value == null ? "" : value;
    }

    private static boolean isInternal(String topic) {
        return topic == null || topic.isEmpty() || topic.startsWith("__");
    }

    private static String brokerState(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        switch (value) {
            case "0":
                return "未运行";
            case "1":
                return "启动中";
            case "2":
                return "恢复中";
            case "3":
                return "运行中";
            case "4":
                return "准备关闭";
            case "5":
                return "关闭中";
            default:
                return "未知(" + value + ")";
        }
    }

    private static void putIfPresent(Map<String, String> stats, String key, String value) {
        if (value != null && !value.isEmpty()) {
            stats.put(key, value);
        }
    }

    private static double sizeBytes(String sizeMb) {
        return Double.parseDouble(sizeMb) * 1024 * 1024;
    }

    private static String mb(double bytes) {
        return String.format(Locale.ROOT, "%.2f", bytes / 1024.0 / 1024.0);
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private static Class<?> attachClass;

    private static synchronized Class<?> attachClass() throws Exception {
        if (attachClass != null) {
            return attachClass;
        }
        ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
        File toolsJar = toolsJar();
        if (toolsJar != null) {
            // 多个 Kafka 实例（bundle :0/:1）各有独立类加载器，若各自新建 URLClassLoader 加载 tools.jar，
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
                throw new IllegalStateException("未找到 tools.jar，当前 Java 运行环境不是完整 JDK，无法 attach Kafka 进程：java.home="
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
     * 按探测 PID attach，并核对目标进程确为 Kafka Broker，防止 PID 复用后连错实例。
     */
    private Object attachKafka(Class<?> vmClass, long pid) throws Exception {
        Object vm;
        try {
            vm = vmClass.getMethod("attach", String.class).invoke(null, String.valueOf(pid));
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException
                    || (cause != null && "com.sun.tools.attach.AttachNotSupportedException".equals(cause.getClass().getName()))) {
                throw new KafkaNotRunningException(kafkaHome);
            }
            throw new IllegalStateException("attach 目标进程失败，pid=" + pid, cause);
        }
        boolean keep = false;
        try {
            Properties props = (Properties) vmClass.getMethod("getSystemProperties").invoke(vm);
            String command = props.getProperty("sun.java.command", "");
            if (!command.contains("kafka.Kafka")) {
                throw new KafkaNotRunningException(kafkaHome);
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
}
