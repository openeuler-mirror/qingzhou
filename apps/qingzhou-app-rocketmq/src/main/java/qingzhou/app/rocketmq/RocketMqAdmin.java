package qingzhou.app.rocketmq;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * 通过随应用发布的 {@link RocketMqSnapshot} 在独立 JVM 中读取 Broker 业务数据。
 * <p>
 * RocketMQ 4.x/5.x 默认不把业务指标注册到平台 MBeanServer，本地 attach 只有 JVM/OS 指标；
 * 而每条 mqadmin 命令都会重启一个 JVM（本机约 3.5s），逐项调用会拖垮页面请求。
 * 因此快照进程一次启动即采集集群、主题、队列和消费组，结果短时缓存，供各模型共享。
 */
final class RocketMqAdmin {
    private static final long CACHE_MILLIS = 15000;
    private static final Map<String, Snapshot> CACHE = Collections.synchronizedMap(new LinkedHashMap<>());

    private final String home;
    private final String namesrv;

    static synchronized RocketMqAdmin get(String home, String namesrv) {
        return new RocketMqAdmin(home, namesrv);
    }

    private RocketMqAdmin(String home, String namesrv) {
        this.home = home;
        this.namesrv = namesrv;
    }

    String namesrv() {
        return namesrv;
    }

    static String namesrvFromConfig(File conf) {
        if (conf == null || !conf.isFile()) return null;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new java.io.FileInputStream(conf), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.startsWith("#")) continue;
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                // 兼容 "namesrvAddr=..." 与 "namesrvAddr = ..." 两种写法
                if (!"namesrvAddr".equals(line.substring(0, eq).trim())) continue;
                String value = line.substring(eq + 1).trim();
                if (!value.isEmpty()) return value.split("[;,]")[0].trim();
            }
        } catch (IOException e) {
            return null;
        }
        return null;
    }

    /** 集群与 Broker 汇总：集群名、Broker 数、版本、收发 TPS、磁盘使用率等。 */
    List<Map<String, String>> clusters() {
        List<Map<String, String>> rows = new ArrayList<>();
        for (String line : snapshot()) {
            if (!line.startsWith("CLUSTER\t")) continue;
            String[] tokens = line.split("\t", -1);
            if (tokens.length < 11) continue;
            Map<String, String> row = new LinkedHashMap<>();
            row.put("cluster", tokens[1]);
            row.put("brokerName", tokens[2]);
            row.put("brokerId", tokens[3]);
            row.put("address", tokens[4]);
            row.put("version", tokens[5]);
            row.put("inTps", tokens[6]);
            row.put("outTps", tokens[7]);
            row.put("diskUsedPercent", tokens[8]);
            row.put("uptimeHours", tokens[9]);
            row.put("processWaitMs", tokens[10]);
            rows.add(row);
        }
        return rows;
    }

    /** 业务主题列表（剔除系统主题、集群名与 Broker 名）。 */
    List<String> topics() {
        Set<String> internal = internalNames();
        List<String> topics = new ArrayList<>();
        for (String line : snapshot()) {
            if (!line.startsWith("TOPIC\t")) continue;
            String topic = line.substring("TOPIC\t".length());
            if (!topic.isEmpty() && !internal.contains(topic)) topics.add(topic);
        }
        Collections.sort(topics);
        return topics;
    }

    /** 主题流量与消息量，按快照中的 STAT 行解析。 */
    Map<String, Map<String, String>> topicStats() {
        Map<String, Map<String, String>> rows = new TreeMap<>();
        for (String line : snapshot()) {
            if (!line.startsWith("STAT\t")) continue;
            String[] tokens = line.split("\t", -1);
            if (tokens.length < 8) continue;
            Map<String, String> row = new LinkedHashMap<>();
            row.put("name", tokens[1]);
            row.put("group", tokens[2]);
            row.put("messages", tokens[3]);
            row.put("accumulation", tokens[3]);
            row.put("inTps", tokens[4]);
            row.put("outTps", tokens[5]);
            row.put("in24h", tokens[6]);
            row.put("out24h", tokens[7]);
            rows.put(tokens[1], row);
        }
        return rows;
    }

    /** 全部业务主题的队列偏移。 */
    List<Map<String, String>> queues() {
        Set<String> internal = internalNames();
        List<Map<String, String>> rows = new ArrayList<>();
        for (String line : snapshot()) {
            if (!line.startsWith("QUEUE\t")) continue;
            String[] tokens = line.split("\t", -1);
            if (tokens.length < 6) continue;
            String topic = tokens[1];
            if (internal.contains(topic)) continue;
            Map<String, String> row = new LinkedHashMap<>();
            row.put("topic", topic);
            row.put("broker", tokens[2]);
            row.put("queueId", tokens[3]);
            row.put("minOffset", tokens[4]);
            row.put("maxOffset", tokens[5]);
            row.put("messages", String.valueOf(Math.max(0,
                    Long.parseLong(tokens[5]) - Long.parseLong(tokens[4]))));
            row.put("lastUpdate", formatTime(tokens.length >= 7 ? tokens[6] : ""));
            row.put("id", topic + "-" + tokens[3]);
            rows.add(row);
        }
        return rows;
    }

    int consumerGroupCount() {
        for (String line : snapshot()) {
            if (line.startsWith("GROUPS\t")) {
                try {
                    return Integer.parseInt(line.substring("GROUPS\t".length()).trim());
                } catch (NumberFormatException e) {
                    return 0;
                }
            }
        }
        return 0;
    }

    private Set<String> internalNames() {
        Set<String> internal = new LinkedHashSet<>();
        internal.add("TBW102");
        internal.add("OFFSET_MOVED_EVENT");
        internal.add("SELF_TEST_TOPIC");
        internal.add("BenchmarkTest");
        internal.add("SCHEDULE_TOPIC_XXXX");
        internal.add("RMQ_SYS_TRANS_HALF_TOPIC");
        internal.add("RMQ_SYS_TRANS_OP_HALF_TOPIC");
        internal.add("RMQ_SYS_TRACE_TOPIC");
        for (Map<String, String> cluster : clusters()) {
            internal.add(cluster.get("cluster"));
            internal.add(cluster.get("brokerName"));
            internal.add(cluster.get("cluster") + "_REPLY_TOPIC");
        }
        for (String line : snapshot()) {
            if (!line.startsWith("TOPIC\t")) continue;
            String topic = line.substring("TOPIC\t".length());
            if (topic.startsWith("%") || topic.startsWith("rmq_sys_") || topic.startsWith("RMQ_SYS_")) {
                internal.add(topic);
            }
        }
        return internal;
    }

    private List<String> snapshot() {
        String key = home + "|" + namesrv;
        Snapshot cached = CACHE.get(key);
        if (cached != null && System.currentTimeMillis() - cached.time < CACHE_MILLIS) {
            return cached.lines;
        }
        List<String> lines = runSnapshot();
        CACHE.put(key, new Snapshot(lines, System.currentTimeMillis()));
        return lines;
    }

    private List<String> runSnapshot() {
        String javaHome = System.getProperty("java.home");
        if (javaHome == null) throw new RocketMqNotRunningException(home);
        File java = new File(javaHome, "bin/java");
        String classpath = home + File.separator + "lib" + File.separator + "*"
                + File.pathSeparator + appJar();

        List<String> command = new ArrayList<>();
        command.add(java.getAbsolutePath());
        command.add("-Xms64m");
        command.add("-Xmx256m");
        command.add("-cp");
        command.add(classpath);
        command.add("qingzhou.app.rocketmq.RocketMqSnapshot");
        command.add(namesrv);

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(new File(home));
        File outFile;
        File errorFile;
        try {
            outFile = File.createTempFile("rocketmq-snapshot-", ".out");
            errorFile = File.createTempFile("rocketmq-snapshot-", ".log");
            builder.redirectOutput(outFile);
            builder.redirectError(errorFile);
        } catch (IOException e) {
            throw new RocketMqNotRunningException(home);
        }
        Process process = null;
        try {
            process = builder.start();
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new RocketMqNotRunningException(home);
            }
            if (process.exitValue() != 0) throw new RocketMqNotRunningException(home);
            List<String> lines = new ArrayList<>();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new java.io.FileInputStream(outFile), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.trim().isEmpty()) lines.add(line);
                }
            }
            return lines;
        } catch (IOException e) {
            throw new RocketMqNotRunningException(home);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RocketMqNotRunningException(home);
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            if (!outFile.delete()) outFile.deleteOnExit();
            if (!errorFile.delete()) errorFile.deleteOnExit();
        }
    }

    /**
     * 本应用 jar 的绝对路径：子进程需要它才能加载 RocketMqSnapshot。
     * <p>
     * 平台以 OSGi Bundle 方式加载应用，{@code getProtectionDomain().getCodeSource()} 可能是 null，
     * 因此依次尝试代码源、类资源 URL、实例 apps 目录，任一可用即可。
     */
    private static String appJar() {
        String fromCodeSource = codeSourceJar();
        if (fromCodeSource != null) return fromCodeSource;

        String fromResource = resourceJar();
        if (fromResource != null) return fromResource;

        String fromInstance = instanceAppJar();
        if (fromInstance != null) return fromInstance;

        throw new IllegalStateException("failed to locate rocketmq app jar");
    }

    private static String codeSourceJar() {
        try {
            java.security.CodeSource codeSource = RocketMqAdmin.class.getProtectionDomain().getCodeSource();
            if (codeSource == null || codeSource.getLocation() == null) return null;
            File jar = new File(codeSource.getLocation().toURI());
            return jar.isFile() ? jar.getAbsolutePath() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String resourceJar() {
        try {
            URL resource = RocketMqAdmin.class.getResource("RocketMqSnapshot.class");
            if (resource == null) return null;
            String url = resource.toString(); // 形如 jar:file:/path/app.jar!/qingzhou/app/rocketmq/...
            int start = url.indexOf("file:");
            int end = url.indexOf("!/");
            if (start < 0 || end < start) return null;
            File jar = new File(url.substring(start + "file:".length(), end));
            return jar.isFile() ? jar.getAbsolutePath() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 实例目录（user.dir 由启动脚本指向 instance）下的 apps 目录兜底查找。 */
    private static String instanceAppJar() {
        String instance = System.getProperty("qingzhou.instance");
        if (instance == null || instance.trim().isEmpty()) instance = System.getProperty("user.dir");
        if (instance == null) return null;
        File[] jars = new File(instance, "apps").listFiles();
        if (jars == null) return null;
        for (File jar : jars) {
            String name = jar.getName().toLowerCase();
            if (jar.isFile() && name.endsWith(".jar") && name.contains("rocketmq")) return jar.getAbsolutePath();
        }
        return null;
    }

    private static String formatTime(String epochMillis) {
        if (epochMillis == null || epochMillis.trim().isEmpty()) return "";
        try {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(Long.parseLong(epochMillis.trim())));
        } catch (NumberFormatException e) {
            return "";
        }
    }

    private static final class Snapshot {
        private final List<String> lines;
        private final long time;

        private Snapshot(List<String> lines, long time) {
            this.lines = lines;
            this.time = time;
        }
    }
}
