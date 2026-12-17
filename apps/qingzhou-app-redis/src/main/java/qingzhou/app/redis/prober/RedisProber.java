package qingzhou.app.redis.prober;

import java.io.*;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

import qingzhou.api.AppContext;
import qingzhou.app.redis.RedisApp;
import qingzhou.logger.Logger;
import redis.clients.jedis.Jedis;

/**
 * Redis 探测器：从本机进程出发，解析 conf / 命令行拿到端口与凭据，再经 RESP 指纹确认，
 * 最终按运行时事实识别部署形态并聚合为实例配置。识别结果完全由 Redis 自身应答决定，宁漏勿误。
 */
public class RedisProber {

    private static final boolean IS_WINDOWS = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
    private static final int CONNECT_TIMEOUT = 2000;
    /** 与 MANIFEST Qingzhou-Detection-Feature-Files 对齐：用于判定安装目录特征文件是否仍在。 */
    private static final String[] FEATURE_FILES = {"redis-server", "src/redis-server", "redis-server.exe"};

    private final AppContext appContext;
    private final Map<String, String> credentials;
    private static Logger logger;

    public RedisProber(AppContext appContext, Map<String, String> credentials) {
        this.appContext = appContext;
        this.credentials = credentials == null ? Collections.<String, String>emptyMap() : credentials;
        logger = appContext.getService(Logger.class);
    }

    /** 探测结果：key 为实例去重 id；activeId 为建议激活的实例（可达优先），无实例时为空。 */
    public static final class Result {
        public final Map<String, Map<String, String>> instances;
        public final String activeId;

        Result(Map<String, Map<String, String>> instances, String activeId) {
            this.instances = instances;
            this.activeId = activeId;
        }
    }

    public Result probe() {
        String anchor = canonical(appContext.getDetectedPath());
        if (anchor == null) {
            return new Result(Collections.<String, Map<String, String>>emptyMap(), null);
        }

        List<Node> nodes = new ArrayList<>();
        for (Proc proc : scanProcesses()) {
            String binary = binaryToken(proc.args);
            if (binary == null) continue;
            String dir = proc.exeDir != null ? proc.exeDir : dirOf(binary);
            if (dir == null || !anchor.equals(dir)) continue;
            Conf conf = new Conf(proc.args);
            Node node = probeNode(proc, conf);
            if (node == null) {
                node = Node.unreachable(proc, conf);
            }
            nodes.add(node);
        }

        // 特征文件仍在但无匹配进程：安装存在、当前未运行；特征文件也不在则返回空（未发现）
        if (nodes.isEmpty() && featureFileExists(anchor)) {
            return new Result(notRunningInstances(anchor), null);
        }
        return aggregate(nodes);
    }

    private static boolean featureFileExists(String anchor) {
        for (String rel : FEATURE_FILES) {
            File feature = new File(anchor, rel.replace('/', File.separatorChar));
            if (feature.isFile()) return true;
        }
        return false;
    }

    private Map<String, Map<String, String>> notRunningInstances(String anchor) {
        Map<String, Map<String, String>> instances = new LinkedHashMap<>();

        // 哨兵形态：sentinel.conf 存在时，按 monitor 行还原被监控 master（当前未运行）
        Conf sentinelConf = readConfFile(new File(anchor, "sentinel.conf"));
        if (sentinelConf != null && !sentinelConf.sentinelMonitors.isEmpty()) {
            for (Map.Entry<String, String> m : sentinelConf.sentinelMonitors.entrySet()) {
                String name = m.getKey();
                String[] hp = m.getValue().split(":");
                Map<String, String> master = new LinkedHashMap<>();
                master.put("id", "sentinel:" + name);
                master.put("name", name + " [哨兵·未运行]");
                master.put("topology", "sentinel");
                master.put("role", "master");
                master.put("mode", "sentinel");
                master.put("sentinelMaster", name);
                master.put("host", hp[0]);
                master.put("port", hp.length > 1 ? hp[1] : "6379");
                master.put("password", "");
                master.put("database", "0");
                master.put("sentinelNodes", "");
                master.put("nodes", "");
                master.put("status", "未运行");
                master.put("detectedPath", anchor);
                master.put("pid", "");
                master.put("version", "");
                instances.put(master.get("id"), master);
            }
            if (!instances.isEmpty()) return instances;
        }

        // 单机/主从/集群：按 redis.conf 静态推断形态
        Conf conf = readConfFile(new File(anchor, "redis.conf"));
        if (conf == null) conf = new Conf("");
        String topology = "standalone";
        String role = "master";
        String mode = "standalone";
        String nodes = "";
        if (conf.clusterEnabled) {
            topology = "cluster";
            role = "node";
            mode = "cluster";
        } else if (conf.replicaHost != null) {
            topology = "replication";
            role = "replica";
            nodes = "master: " + conf.replicaHost + ":" + conf.replicaPort;
        }
        Map<String, String> cfg = new LinkedHashMap<>();
        cfg.put("id", "notrunning");
        cfg.put("name", anchor + " [未运行]");
        cfg.put("topology", topology);
        cfg.put("role", role);
        cfg.put("host", resolveHost(conf));
        cfg.put("serverIp", serverIp());
        cfg.put("port", String.valueOf(conf.port));
        cfg.put("password", "");
        cfg.put("database", "0");
        cfg.put("detectedPath", anchor);
        cfg.put("pid", "");
        cfg.put("version", "");
        cfg.put("status", "未运行");
        cfg.put("mode", mode);
        cfg.put("nodes", nodes);
        instances.put("notrunning", cfg);
        return instances;
    }

    private static Conf readConfFile(File file) {
        if (file == null || !file.isFile()) return null;
        Conf conf = new Conf("");
        conf.readConf(file, 0);
        return conf;
    }

    // ---------- 进程枚举 ----------

    private static final class Proc {
        final String pid;
        final String args;
        final String exeDir;

        Proc(String pid, String args) {
            this.pid = pid;
            this.args = args;
            this.exeDir = exeDirOf(pid);
        }
    }

    private List<Proc> scanProcesses() {
        String[] cmd = IS_WINDOWS
                ? new String[]{"powershell", "-NoProfile", "-Command",
                        "[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding -ArgumentList $false; "
                                + "Get-WmiObject Win32_Process -ErrorAction SilentlyContinue | ForEach-Object { "
                                + "if ($_.CommandLine) { '{0} {1}' -f $_.ProcessId, ($_.CommandLine -replace '\\r|\\n', ' ') } }"}
                : new String[]{"ps", "-ww", "-e", "-o", "pid=,args="};
        List<Proc> result = new ArrayList<>();
        Process process = null;
        try {
            process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    Proc proc = parseLine(line);
                    if (proc != null) result.add(proc);
                }
            }
        } catch (Exception e) {
            warn("redis process scan failed", e);
        } finally {
            if (process != null) process.destroyForcibly();
        }
        return result;
    }

    private Proc parseLine(String line) {
        String trimmed = line.trim();
        if (trimmed.isEmpty()) return null;
        int end = 0;
        while (end < trimmed.length() && !Character.isWhitespace(trimmed.charAt(end))) end++;
        String head = trimmed.substring(0, end);
        if (!isDigits(head)) return null;
        return new Proc(head, end < trimmed.length() ? trimmed.substring(end).trim() : "");
    }

    private static boolean isDigits(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) return false;
        }
        return true;
    }

    // 按 token 精确匹配 redis 可执行文件名，避免 redis-server-checker 之类的子串误命中
    private static String binaryToken(String args) {
        for (String token : args.trim().split("\\s+")) {
            String base = baseName(token);
            if ("redis-server".equalsIgnoreCase(base) || "redis-sentinel".equalsIgnoreCase(base)) {
                return token;
            }
        }
        return null;
    }

    private static String baseName(String path) {
        String name = path.replace('\\', '/');
        int idx = name.lastIndexOf('/');
        if (idx >= 0) name = name.substring(idx + 1);
        if (name.length() > 4 && name.regionMatches(true, name.length() - 4, ".exe", 0, 4)) {
            name = name.substring(0, name.length() - 4);
        }
        return name;
    }

    private static String dirOf(String binaryToken) {
        String normalized = binaryToken.replace('\\', '/');
        int idx = normalized.lastIndexOf('/');
        return idx > 0 ? canonical(normalized.substring(0, idx)) : null;
    }

    // Linux 下取进程二进制真实目录：/proc/pid/exe 跟随 symlink，相对路径或裸命令名启动也能正确定位。
    // 其余平台返回 null，由调用方回退到命令行前缀解析。
    private static String exeDirOf(String pid) {
        if (IS_WINDOWS || pid == null) return null;
        try {
            File parent = new File("/proc/" + pid + "/exe").getCanonicalFile().getParentFile();
            return parent == null ? null : parent.getCanonicalPath();
        } catch (Exception e) {
            return null;
        }
    }

    private static String canonical(String path) {
        if (path == null || path.isEmpty()) return null;
        try {
            return new File(path).getCanonicalPath();
        } catch (IOException e) {
            return new File(path).getAbsolutePath();
        }
    }

    // ---------- conf / 命令行解析 ----------

    private static final class Conf {
        String host;
        int port = 6379;
        String password = "";
        boolean sentinel;
        private boolean explicitPort;
        String replicaHost;
        String replicaPort;
        boolean clusterEnabled;
        final Map<String, String> sentinelAuthPass = new LinkedHashMap<>();
        final Map<String, String> sentinelMonitors = new LinkedHashMap<>();

        Conf(String args) {
            String confPath = null;
            List<String> tokens = Arrays.asList(args.trim().split("\\s+"));
            boolean sawBinary = false;
            for (int i = 0; i < tokens.size(); i++) {
                String token = tokens.get(i);
                String base = baseName(token);
                if (!sawBinary) {
                    if ("redis-server".equalsIgnoreCase(base) || "redis-sentinel".equalsIgnoreCase(base)) {
                        sawBinary = true;
                        sentinel = "redis-sentinel".equalsIgnoreCase(base);
                    }
                    continue;
                }
                if (token.startsWith("--")) {
                    String key = token.substring(2);
                    String value = null;
                    int eq = key.indexOf('=');
                    if (eq > 0) {
                        value = key.substring(eq + 1);
                        key = key.substring(0, eq);
                    } else if (needsValue(key) && i + 1 < tokens.size()) {
                        value = tokens.get(++i);
                    }
                    applyFlag(key, value);
                } else if (isPortSpec(token)) {
                    applyPortSpec(token);
                } else if (confPath == null && !token.startsWith("-")) {
                    confPath = token;
                }
            }
            if (confPath != null) {
                readConf(new File(confPath), 0);
            }
            if (sentinel && !explicitPort) {
                port = 26379;
            }
        }

        private boolean needsValue(String key) {
            return "port".equalsIgnoreCase(key) || "bind".equalsIgnoreCase(key)
                    || "requirepass".equalsIgnoreCase(key);
        }

        private void applyFlag(String key, String value) {
            if ("sentinel".equalsIgnoreCase(key)) {
                sentinel = true;
            } else if ("port".equalsIgnoreCase(key) && value != null) {
                port = parseInt(value, port);
                explicitPort = true;
            } else if ("bind".equalsIgnoreCase(key) && value != null) {
                host = value;
            } else if ("requirepass".equalsIgnoreCase(key) && value != null) {
                password = value;
            }
        }

        private void applyPortSpec(String token) {
            String spec = token;
            if (spec.startsWith("*")) spec = spec.substring(1);
            if (spec.startsWith(":")) {
                port = parseInt(spec.substring(1), port);
                explicitPort = true;
            } else {
                int idx = spec.lastIndexOf(':');
                if (idx > 0) {
                    host = spec.substring(0, idx);
                    port = parseInt(spec.substring(idx + 1), port);
                    explicitPort = true;
                }
            }
        }

        private void readConf(File file, int depth) {
            if (depth > 3 || file == null || !file.isFile()) return;
            try {
                for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
                    int space = firstWhitespace(trimmed);
                    if (space <= 0) continue;
                    String key = trimmed.substring(0, space);
                    String value = trimmed.substring(space).trim();
                    if ("port".equalsIgnoreCase(key)) {
                        if (!explicitPort) {
                            port = parseInt(value, port);
                            explicitPort = true;
                        }
                    } else if ("bind".equalsIgnoreCase(key)) {
                        host = value;
                    } else if ("requirepass".equalsIgnoreCase(key)) {
                        password = value;
                    } else if ("replicaof".equalsIgnoreCase(key) || "slaveof".equalsIgnoreCase(key)) {
                        String[] parts = value.split("\\s+");
                        if (parts.length >= 2) {
                            replicaHost = parts[0];
                            replicaPort = parts[1];
                        }
                    } else if ("cluster-enabled".equalsIgnoreCase(key)) {
                        clusterEnabled = "yes".equalsIgnoreCase(value);
                    } else if ("sentinel".equalsIgnoreCase(key)
                            && "monitor".equalsIgnoreCase(firstToken(value))) {
                        sentinel = true;
                        String rest = value.substring(firstToken(value).length()).trim();
                        String[] parts = rest.split("\\s+");
                        if (parts.length >= 3) {
                            sentinelMonitors.put(parts[0], parts[1] + ":" + parts[2]);
                        }
                    } else if ("sentinel".equalsIgnoreCase(key)
                            && "auth-pass".equalsIgnoreCase(firstToken(value))) {
                        String rest = value.substring(firstToken(value).length()).trim();
                        int sp = firstWhitespace(rest);
                        if (sp > 0) {
                            sentinelAuthPass.put(rest.substring(0, sp), rest.substring(sp).trim());
                        }
                    }
                }
            } catch (Exception e) {
                warn("failed to read redis conf: " + file, e);
            }
        }
    }

    private static boolean isPortSpec(String token) {
        return token.startsWith("*:") || token.startsWith(":") || token.matches("[\\w\\.\\-]+:\\d+");
    }

    private static int firstWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) return i;
        }
        return -1;
    }

    private static String firstToken(String s) {
        int idx = firstWhitespace(s);
        return idx > 0 ? s.substring(0, idx) : s;
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    // ---------- RESP 探测 ----------

    private static final class Node {
        String id;
        final String pid;
        final String detectedPath;
        final String host;
        final int port;
        final String password;
        String topology = "standalone";
        String role = "master";
        String version = "";
        String masterHost = "";
        String masterPort = "";
        final List<String> clusterNodes = new ArrayList<>();
        final Map<String, String> sentinelAuthPass = new LinkedHashMap<>();
        boolean reachable;

        Node(Proc proc, Conf conf, String host) {
            this.pid = proc.pid;
            this.detectedPath = proc.exeDir != null ? proc.exeDir : dirOf(binaryToken(proc.args));
            this.host = host;
            this.port = conf.port;
            this.password = conf.password;
            this.sentinelAuthPass.putAll(conf.sentinelAuthPass);
        }

        static Node unreachable(Proc proc, Conf conf) {
            Node node = new Node(proc, conf, resolveHost(conf));
            node.reachable = false;
            return node;
        }
    }

    private Node probeNode(Proc proc, Conf conf) {
        String host = resolveHost(conf);
        String override = credentialPassword(host, conf.port);
        if (override != null && !override.isEmpty()) {
            conf.password = override; // 补填凭据优先于 conf/命令行解析
        }
        Node node = new Node(proc, conf, host);
        try (Jedis jedis = new Jedis(host, conf.port, CONNECT_TIMEOUT, CONNECT_TIMEOUT)) {
            if (!conf.password.isEmpty()) jedis.auth(conf.password);
            if (!"PONG".equalsIgnoreCase(jedis.ping())) return null;

            String server = jedis.info("server");
            String mode = infoValue(server, "redis_mode");
            if (mode == null) return null; // 非 Redis 服务：RESP 指纹不过
            node.version = infoValue(server, "redis_version");
            node.reachable = true;

            if ("sentinel".equalsIgnoreCase(mode)) {
                node.topology = "sentinel";
                node.role = "sentinel";
                probeSentinel(jedis, node);
            } else {
                String repl = jedis.info("replication");
                String role = infoValue(repl, "role");
                node.role = "slave".equalsIgnoreCase(role) ? "replica" : "master";
                node.masterHost = infoValue(repl, "master_host");
                node.masterPort = infoValue(repl, "master_port");
                // 单机与主从的判据：角色为从，或主节点挂了从节点（connected_slaves>0），即为主从复制形态；
                // 否则（仅一个主节点且无从）保持默认的单机形态
                if ("slave".equalsIgnoreCase(role)
                        || ("master".equalsIgnoreCase(role) && parseInt(infoValue(repl, "connected_slaves"), 0) > 0)) {
                    node.topology = "replication";
                }
                if ("cluster".equalsIgnoreCase(mode)) {
                    node.topology = "cluster";
                    node.role = "node";
                    parseClusterNodes(jedis.clusterNodes(), node.clusterNodes);
                }
            }
            return node;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 取 host:port 对应的补填凭据；127.0.0.1 与 agent 本机对外 IP 视为同一地址。
     * bind 通配（0.0.0.0 / * / ::）时探测连接用 127.0.0.1，但实例列表展示的是对外 IP，
     * 用户补凭据常按展示地址填写，因此两种写法都要能命中。
     */
    private String credentialPassword(String host, int port) {
        String override = credentials.get(host + ":" + port);
        if (override != null && !override.isEmpty()) return override;
        String ip = serverIp();
        if ("127.0.0.1".equals(ip)) return null;
        if ("127.0.0.1".equals(host)) {
            return credentials.get(ip + ":" + port);
        }
        if (ip.equals(host)) {
            return credentials.get("127.0.0.1:" + port);
        }
        return null;
    }

    private void probeSentinel(Jedis jedis, Node node) {
        try {
            for (Map<String, String> master : jedis.sentinelMasters()) {
                String name = master.get("name");
                String ip = master.get("ip");
                String port = master.get("port");
                if (name == null || ip == null || port == null) continue;
                node.clusterNodes.add(name + "=" + ip + ":" + port);
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * 哨兵实例能否切换：数据连接走 JedisSentinelPool，哨兵与 master 共用同一份密码，
     * 任一端连不上都会在切换时报"Could not get a resource from the pool"，因此这里按同一口径预检。
     */
    private static boolean switchable(String masterAddr, String password, Set<String> sentinelAddrs) {
        if (!pingable(masterAddr, password)) return false;
        for (String sentinelAddr : sentinelAddrs) {
            if (!pingable(sentinelAddr, password)) return false;
        }
        return true;
    }

    private static boolean pingable(String addr, String password) {
        String[] hp = addr.split(":");
        if (hp.length < 2) return false;
        try (Jedis jedis = new Jedis(hp[0], parseInt(hp[1], 0), CONNECT_TIMEOUT, CONNECT_TIMEOUT)) {
            if (password != null && !password.isEmpty()) jedis.auth(password);
            return "PONG".equalsIgnoreCase(jedis.ping());
        } catch (Exception e) {
            return false;
        }
    }

    private static void parseClusterNodes(String clusterNodes, List<String> out) {
        if (clusterNodes == null) return;
        for (String line : clusterNodes.split("\\n")) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length >= 2 && parts[1].contains(":")) {
                out.add(parts[1].split("@")[0]);
            }
        }
    }

    private static String resolveHost(Conf conf) {
        String bind = conf.host;
        if (bind == null || bind.isEmpty() || "*".equals(bind) || "0.0.0.0".equals(bind) || "::".equals(bind)) {
            return "127.0.0.1";
        }
        return bind;
    }

    /** 本机非回环 IPv4，作为通配 bind（0.0.0.0 / * / ::）时的对外展示与连接地址。 */
    private static String serverIp() {
        try {
            for (Enumeration<NetworkInterface> e = NetworkInterface.getNetworkInterfaces(); e.hasMoreElements(); ) {
                NetworkInterface ni = e.nextElement();
                if (ni.isLoopback() || !ni.isUp()) continue;
                for (Enumeration<InetAddress> a = ni.getInetAddresses(); a.hasMoreElements(); ) {
                    InetAddress addr = a.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "127.0.0.1";
    }

    private static String infoValue(String info, String key) {
        if (info == null) return null;
        for (String line : info.split("\\r?\\n")) {
            if (line.startsWith(key + ":")) {
                return line.substring(key.length() + 1).trim();
            }
        }
        return null;
    }

    // ---------- 拓扑聚合 ----------

    private Result aggregate(List<Node> nodes) {
        Map<String, Map<String, String>> instances = new LinkedHashMap<>();

        // 集群：成员集合有交集的节点归为同一集群，身份用最小地址的稳定短码
        List<Node> clusters = new ArrayList<>();
        for (Node node : nodes) {
            if (!"cluster".equals(node.topology) || !node.reachable) continue;
            Node target = null;
            for (Node cluster : clusters) {
                if (overlap(cluster.clusterNodes, node.clusterNodes)) {
                    target = cluster;
                    break;
                }
            }
            if (target == null) {
                clusters.add(node);
            } else {
                for (String member : node.clusterNodes) {
                    if (!target.clusterNodes.contains(member)) target.clusterNodes.add(member);
                }
            }
        }
        for (Node cluster : clusters) {
            cluster.id = "cluster:" + minNodeId(cluster);
            instances.put(cluster.id, instance(cluster));
        }

        // 哨兵：每个被监控 master 生成一个哨兵监控实例（数据连接走 JedisSentinelPool，failover 自动跟主）
        Set<String> sentinelAddrs = new LinkedHashSet<>();
        List<Node> sentinels = new ArrayList<>();
        for (Node node : nodes) {
            if ("sentinel".equals(node.topology)) {
                sentinels.add(node);
                sentinelAddrs.add(node.host + ":" + node.port);
            }
        }
        for (Node sentinel : sentinels) {
            for (String entry : sentinel.clusterNodes) {
                int eq = entry.indexOf('=');
                if (eq <= 0) continue;
                String name = entry.substring(0, eq);
                String addr = entry.substring(eq + 1);
                if (instances.containsKey("sentinel:" + name)) continue;
                Map<String, String> master = new LinkedHashMap<>();
                master.put("id", "sentinel:" + name);
                master.put("name", name + " [哨兵]");
                master.put("topology", "sentinel");
                master.put("role", "master");
                master.put("mode", "sentinel");
                master.put("sentinelMaster", name);
                String[] hp = addr.split(":");
                master.put("host", hp[0]);
                master.put("port", hp.length > 1 ? hp[1] : "6379");
                // 进程号/版本取 master 地址对应的本机节点（含连不上的：进程在但凭据不明），找不到则留空；探测路径取哨兵进程
                String pid = "";
                String version = "";
                for (Node node : nodes) {
                    if ((node.host + ":" + node.port).equals(addr)) {
                        if (node.pid != null) pid = node.pid;
                        if (node.version != null) version = node.version;
                        break;
                    }
                }
                master.put("pid", pid);
                master.put("version", version);
                master.put("detectedPath", sentinel.detectedPath == null ? "" : sentinel.detectedPath);
                String sentinelPassword = sentinel.sentinelAuthPass.containsKey(name)
                        ? sentinel.sentinelAuthPass.get(name) : sentinel.password;
                // 补填凭据优先于 conf 解析（与 probeNode 一致），否则用户补了 master 凭据后哨兵实例仍连不上
                String override = credentialPassword(hp[0], parseInt(hp.length > 1 ? hp[1] : "6379", 6379));
                if (override != null && !override.isEmpty()) sentinelPassword = override;
                master.put("password", RedisApp.encryptPassword(sentinelPassword));
                master.put("database", "0");
                master.put("sentinelNodes", join(sentinelAddrs, ","));
                master.put("nodes", join(sentinelAddrs, "\n"));
                // 状态按实际连通性给出：连不上就标"待补凭据"，切换动作随 display 隐藏，不再出现点下去才失败
                master.put("status", switchable(addr, sentinelPassword, sentinelAddrs) ? "可达" : "待补凭据");
                instances.put(master.get("id"), master);
            }
        }

        // 单机 / 主从：每个节点一个实例，标注角色与主从关联
        for (Node node : nodes) {
            if ("cluster".equals(node.topology) || "sentinel".equals(node.topology) || !node.reachable) continue;
            node.id = node.host + ":" + node.port;
            instances.put(node.id, instance(node));
        }

        // 探测到但连不上的节点也要展示，标"待补凭据"，便于用户看到进程存在但凭据/端口不明
        for (Node node : nodes) {
            if (!node.reachable) {
                node.id = "probe:" + node.host + ":" + node.port;
                instances.put(node.id, instance(node));
            }
        }

        return new Result(instances, chooseActive(instances));
    }

    private Map<String, String> instance(Node node) {
        Map<String, String> cfg = new LinkedHashMap<>();
        cfg.put("id", node.id);
        cfg.put("name", displayName(node));
        cfg.put("topology", node.topology);
        cfg.put("role", node.role);
        cfg.put("host", node.host);
        cfg.put("serverIp", serverIp());
        cfg.put("port", String.valueOf(node.port));
        cfg.put("password", RedisApp.encryptPassword(node.password));
        cfg.put("database", "0");
        cfg.put("detectedPath", node.detectedPath == null ? "" : node.detectedPath);
        cfg.put("pid", node.pid);
        cfg.put("version", node.version);
        cfg.put("status", node.reachable ? "可达" : "待补凭据");

        if ("cluster".equals(node.topology)) {
            cfg.put("mode", "cluster");
            cfg.put("clusterNodes", join(node.clusterNodes, ","));
            cfg.put("nodes", join(node.clusterNodes, "\n"));
        } else {
            cfg.put("mode", "standalone");
            if ("replica".equals(node.role) && !node.masterHost.isEmpty()) {
                cfg.put("nodes", "master: " + node.masterHost + ":" + node.masterPort);
            }
        }
        return cfg;
    }

    private String displayName(Node node) {
        String host = node.host;
        if ("127.0.0.1".equals(host)) {
            host = serverIp();
        }
        String addr = host + ":" + node.port;
        switch (node.topology) {
            case "cluster":
                return addr + " [集群]";
            case "sentinel":
                return addr + " [哨兵节点]";
            case "replication":
                return "replica".equals(node.role) ? addr + " [主从·从]" : addr + " [主从·主]";
            default:
                return addr + " [单机]";
        }
    }

    private String chooseActive(Map<String, Map<String, String>> instances) {
        // 优先可达的数据实例（单机/主从/集群/哨兵监控），哨兵节点与待补凭据实例不做默认激活
        for (Map<String, String> cfg : instances.values()) {
            if ("可达".equals(cfg.get("status")) && !"sentinel".equals(cfg.get("role"))) {
                return cfg.get("id");
            }
        }
        return null;
    }

    private static boolean overlap(List<String> a, List<String> b) {
        if (a.isEmpty() || b.isEmpty()) return false;
        for (String item : a) {
            if (b.contains(item)) return true;
        }
        return false;
    }

    private static String minNodeId(Node cluster) {
        // 集群身份：最小成员地址的稳定短码（成员集跨重启稳定，failover/扩缩容仅漂移成员而非键）
        List<String> sorted = new ArrayList<>(cluster.clusterNodes);
        Collections.sort(sorted);
        String addr = sorted.isEmpty() ? "unknown" : sorted.get(0);
        return Integer.toHexString(addr.hashCode() & 0xFFFFFF);
    }

    private static String join(Collection<String> items, String separator) {
        StringBuilder sb = new StringBuilder();
        for (String item : items) {
            if (sb.length() > 0) sb.append(separator);
            sb.append(item);
        }
        return sb.toString();
    }

    private static void warn(String message, Throwable e) {
        if (logger != null) logger.warn(message, e);
    }
}
