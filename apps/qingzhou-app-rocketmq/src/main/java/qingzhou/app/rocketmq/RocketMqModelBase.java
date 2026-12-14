package qingzhou.app.rocketmq;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import qingzhou.api.ModelBase;

/** RocketMQ 模型基类：安装路径、进程 PID、JMX 连接、列表过滤分页与管理命令的公共入口。 */
public class RocketMqModelBase extends ModelBase {

    public String getRocketMqBaseDir() {
        String basePath = getAppContext().getDetectedPath();
        if (basePath == null || basePath.isEmpty()) {
            throw new IllegalStateException("rocketmq path is empty");
        }
        // 启动脚本类路径形如 <base>/bin/../conf，探测到的路径含 bin/..，需归一化
        return canonical(basePath);
    }

    protected final long pid() {
        Long pid = getAppContext().getDetectedPid();
        if (pid == null) throw new RocketMqNotRunningException(getRocketMqBaseDir());
        return pid;
    }

    protected final <T> T read(RocketMqJmx.Reader<T> reader) throws Exception {
        return RocketMqJmx.read(getRocketMqBaseDir(), pid(), reader);
    }

    protected final RocketMqAdmin admin() {
        return RocketMqAdmin.get(getRocketMqBaseDir(), namesrvAddr());
    }

    /**
     * Namesrv 地址：优先跟随运行中 Broker 的启动参数（-n 或 -c 指定的配置文件），
     * 其次环境变量，再退到安装目录里的静态配置，最后回落到本地默认端口。
     * <p>
     * 多套安装/多端口共存时，安装目录里的 broker.conf 可能只是模板，与实际进程不一致，
     * 因此进程启动参数最可靠。
     */
    private String namesrvAddr() {
        String fromProcess = namesrvFromProcess();
        if (fromProcess != null) return fromProcess;

        String env = System.getenv("NAMESRV_ADDR");
        if (env != null && !env.trim().isEmpty()) {
            return env.split("[;,]")[0].trim();
        }
        for (String name : new String[]{"broker-local.conf", "broker.conf"}) {
            File conf = new File(getRocketMqBaseDir(), "conf/" + name);
            String addr = RocketMqAdmin.namesrvFromConfig(conf);
            if (addr != null) return addr;
        }
        return "127.0.0.1:9876";
    }

    /**
     * 从运行中的 Broker 进程读取 namesrv：优先 -n，其次 -c 指向的配置文件。
     * 多套安装共存时优先按安装目录匹配 Broker 进程，避免平台探测到的 PID 指向同机另一套实例
     * （甚至 NameServer）；都读不到时返回 null，由调用方回落到静态配置。
     */
    private String namesrvFromProcess() {
        for (String command : brokerCommands()) {
            String addr = namesrvFromCommand(command);
            if (addr != null) return addr;
        }
        return null;
    }

    /** 候选 Broker 启动命令行：先找与安装目录匹配的 Broker 进程，再退回平台探测到的 PID。 */
    private List<String> brokerCommands() {
        List<String> commands = new ArrayList<>();
        try {
            Process process = new ProcessBuilder("ps", "-axo", "command=")
                    .redirectErrorStream(true).start();
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(process.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.contains("org.apache.rocketmq.broker.BrokerStartup")) continue;
                    if (mentionsBaseDir(line)) commands.add(line);
                }
            }
            process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // 无 ps 或受限环境：走下面的 PID 兜底
        }
        try {
            String command = commandLine(pid());
            if (command != null && !command.isEmpty()) commands.add(command);
        } catch (RuntimeException ignored) {
            // 未探测到 PID
        }
        return commands;
    }

    private boolean mentionsBaseDir(String command) {
        String base = getRocketMqBaseDir();
        if (command.contains(base)) return true;
        String canonical = canonical(base);
        if (command.contains(canonical)) return true;
        // macOS 的 /tmp 实际是 /private/tmp：两侧都放宽匹配
        return canonical.startsWith("/private")
                && command.contains(canonical.substring("/private".length()));
    }

    private String namesrvFromCommand(String command) {
        String direct = optionValue(command, "-n");
        if (direct != null && !direct.trim().isEmpty()) {
            return direct.split("[;,]")[0].trim();
        }

        String confPath = optionValue(command, "-c");
        if (confPath == null || confPath.trim().isEmpty()) return null;
        File conf = new File(confPath);
        if (!conf.isAbsolute()) {
            conf = new File(getRocketMqBaseDir(), confPath);
            if (!conf.isFile()) {
                // 进程工作目录不一定是安装目录，再按 conf 目录名兜底
                conf = new File(getRocketMqBaseDir(), "conf/" + new File(confPath).getName());
            }
        }
        return RocketMqAdmin.namesrvFromConfig(conf);
    }

    private String commandLine(long pid) {
        try {
            Process process = new ProcessBuilder("ps", "-o", "command=", "-p", String.valueOf(pid))
                    .redirectErrorStream(true).start();
            StringBuilder command = new StringBuilder();
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(process.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) command.append(line).append(' ');
            }
            process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
            return command.toString().trim();
        } catch (Exception e) {
            return null;
        }
    }

    /** 取启动参数值，兼容 "-c value" 与 "-c=value" 两种写法。 */
    private static String optionValue(String command, String option) {
        String[] parts = command.split("\\s+");
        for (int i = 0; i < parts.length; i++) {
            if (option.equals(parts[i]) && i + 1 < parts.length) {
                return unquote(parts[i + 1]);
            }
            if (parts[i].startsWith(option + "=")) {
                return unquote(parts[i].substring(option.length() + 1));
            }
        }
        return null;
    }

    private static String unquote(String value) {
        if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
                || value.startsWith("'") && value.endsWith("'"))) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    protected List<Map<String, String>> filterByQuery(List<Map<String, String>> data, Map<String, String> query) {
        if (query == null || query.isEmpty()) return data;
        return data.stream().filter(item -> matchesQuery(item, query)).collect(Collectors.toList());
    }

    private boolean matchesQuery(Map<String, String> item, Map<String, String> query) {
        for (Map.Entry<String, String> entry : query.entrySet()) {
            String queryValue = entry.getValue();
            if (queryValue != null && !queryValue.trim().isEmpty()) {
                String itemValue = item.get(entry.getKey());
                if (itemValue == null || !itemValue.toLowerCase().contains(queryValue.toLowerCase())) return false;
            }
        }
        return true;
    }

    protected List<String[]> buildListResult(List<Map<String, String>> data, int pageNum, int pageSize, String[] listFields) {
        int fromIndex = (pageNum - 1) * pageSize;
        int endIndex = Math.min(fromIndex + pageSize, data.size());
        List<String[]> result = new ArrayList<>();
        for (int i = fromIndex; i < endIndex; i++) {
            Map<String, String> item = data.get(i);
            result.add(Arrays.stream(listFields).map(field -> item.getOrDefault(field, "")).toArray(String[]::new));
        }
        return result;
    }

    private static String canonical(String path) {
        try {
            return new File(path).getCanonicalPath();
        } catch (IOException e) {
            throw new IllegalStateException("failed to resolve RocketMQ install path: " + path, e);
        }
    }
}
