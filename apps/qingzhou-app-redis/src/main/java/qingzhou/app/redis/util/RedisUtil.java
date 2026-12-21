package qingzhou.app.redis.util;

import java.io.File;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import java.util.function.Function;

import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import redis.clients.jedis.*;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.exceptions.JedisException;
import redis.clients.jedis.params.ScanParams;
import redis.clients.jedis.resps.ScanResult;
import redis.clients.jedis.resps.Slowlog;

public class RedisUtil {

    private String mode;
    private String role;
    private String host;
    private int port;
    private String password;
    private int database;
    private int timeout = 60000;
    private Set<String> sentinelNodes;
    private String sentinelMaster;
    private String clusterNodesStr;
    private String sentinelNodesStr;
    private boolean tls;


    private JedisPool jedisPool;
    private JedisSentinelPool jedisSentinelPool;
    private volatile JedisCluster jedisCluster;

    private volatile boolean connected = false;
    private volatile String redisVersion;
    private volatile long lastHealthCheckTime = 0;
    private static final long HEALTH_CHECK_INTERVAL = 30000;

    private final Object infoLock = new Object();
    private CompletableFuture<Map<String, String>> cachedAggregatedInfo;
    private long cachedAggregatedInfoTime;
    // 只跟踪本机直连实例。已离线的进程不能给同端口新实例提供缓存。
    private volatile String localInfoPid;
    private long cachedInfoStart;
    private static final long MONITOR_CACHE_MS = 10_000;
    private volatile ClusterRoles cachedRoles;

    private static final class ClusterRoles {
        final Map<String, ConnectionPool> nodes;
        final List<ConnectionPool> masters;
        final boolean isComplete;
        final long readTime;

        ClusterRoles(Map<String, ConnectionPool> nodes, List<ConnectionPool> masters, boolean isComplete, long readTime) {
            this.nodes = nodes;
            this.masters = masters;
            this.isComplete = isComplete && !masters.isEmpty();
            this.readTime = readTime;
        }
    }

    public void init(Properties props) {
        localInfoPid = null;
        mode = props.getProperty("redis.mode", "standalone");
        role = props.getProperty("redis.role", "master");
        password = props.getProperty("redis.password", "");
        if (password == null) password = "";
        host = props.getProperty("redis.host", "127.0.0.1");
        port = Integer.parseInt(props.getProperty("redis.port", "6379"));
        database = Integer.parseInt(props.getProperty("redis.database", "0"));
        sentinelMaster = props.getProperty("redis.sentinel.master", "mymaster");
        sentinelNodesStr = props.getProperty("redis.sentinel.nodes", "");
        clusterNodesStr = props.getProperty("redis.cluster.nodes", "");
        tls = Boolean.parseBoolean(props.getProperty("redis.tls", "false"));
        initConnection();
    }

    public void init(Map<String, String> config) {
        mode = config.getOrDefault("mode", "standalone");
        String pid = config.get("pid");
        localInfoPid = "standalone".equals(mode) && pid != null && pid.matches("[0-9]+")
                && new File("/proc/self").isDirectory() ? pid : null;
        role = config.getOrDefault("role", "master");
        password = config.getOrDefault("password", "");
        if (password == null) password = "";
        host = config.getOrDefault("host", "127.0.0.1");
        port = Integer.parseInt(config.getOrDefault("port", "6379"));
        database = Integer.parseInt(config.getOrDefault("database", "0"));
        sentinelMaster = config.getOrDefault("sentinelMaster", "mymaster");
        sentinelNodesStr = config.getOrDefault("sentinelNodes", "");
        clusterNodesStr = config.getOrDefault("clusterNodes", "");
        tls = Boolean.parseBoolean(config.getOrDefault("tls", "false"));
        initConnection();
    }

    private void initConnection() {
        close();

        try {
            if ("cluster".equals(mode)) {
                if (database != 0) {
                    throw new JedisException("Redis Cluster 只支持 database 0，当前配置 database=" + database);
                }
                initClusterPool();
            } else if ("sentinel".equals(mode)) {
                initSentinelPool();
            } else {
                initStandalonePool();
            }


            if ("cluster".equals(mode)) {
                jedisCluster.ping();
                redisVersion = getClusterVersion();
            } else {
                execute(jedis -> {
                    jedis.ping();
                    String info = jedis.info("Server");
                    redisVersion = extractVersionFromInfo(info);
                    return null;
                });
            }
            connected = true;
            lastHealthCheckTime = System.currentTimeMillis();
        } catch (Exception e) {
            connected = false;
            redisVersion = null;
            throw new JedisException("Redis 连接失败: " + e.getMessage(), e);
        }
    }

    private String getClusterVersion() {
        try {
            return readClusterNode(jedis -> extractVersionFromInfo(jedis.info("Server")));
        } catch (Exception ignored) {
            return "unknown";
        }
    }

    private String extractVersionFromInfo(String info) {
        if (info == null) return "unknown";
        for (String line : info.split("\r?\n")) {
            if (line.startsWith("redis_version:")) {
                return line.substring("redis_version:".length()).trim();
            }
        }
        return "unknown";
    }

    private void initStandalonePool() {
        JedisPoolConfig poolConfig = createPoolConfig();
        if (tls) {
            DefaultJedisClientConfig clientConfig = DefaultJedisClientConfig.builder()
                    .connectionTimeoutMillis(timeout)
                    .socketTimeoutMillis(timeout)
                    .password(password.isEmpty() ? null : password)
                    .database(database)
                    .ssl(true)
                    .build();
            jedisPool = new JedisPool(poolConfig, new HostAndPort(host, port), clientConfig);
        } else if (!password.isEmpty()) {
            jedisPool = new JedisPool(poolConfig, host, port, timeout, password, database);
        } else {
            jedisPool = new JedisPool(poolConfig, host, port, timeout, null, database);
        }
    }

    private void initSentinelPool() {
        if (tls) {
            throw new JedisException("哨兵模式暂不支持 TLS 连接");
        }
        Set<String> sentinels = new HashSet<>();
        if (sentinelNodesStr != null && !sentinelNodesStr.isEmpty()) {
            for (String node : sentinelNodesStr.split("[,\n]")) {
                String trimmed = node.trim();
                if (!trimmed.isEmpty()) sentinels.add(trimmed);
            }
        }
        this.sentinelNodes = sentinels;

        JedisPoolConfig poolConfig = createPoolConfig();
        if (!password.isEmpty()) {
            jedisSentinelPool = new JedisSentinelPool(sentinelMaster, sentinels, poolConfig, timeout, password, database);
        } else {
            jedisSentinelPool = new JedisSentinelPool(sentinelMaster, sentinels, poolConfig, timeout, null, database);
        }
    }

    private void initClusterPool() {
        if (tls) {
            throw new JedisException("集群模式暂不支持 TLS 连接");
        }
        Set<HostAndPort> nodes = new HashSet<>();
        if (clusterNodesStr != null && !clusterNodesStr.isEmpty()) {
            for (String node : clusterNodesStr.split("[,\n]")) {
                String[] parts = node.trim().split(":");
                if (parts.length >= 2) {
                    nodes.add(new HostAndPort(parts[0], Integer.parseInt(parts[1])));
                }
            }
        }

        GenericObjectPoolConfig<Connection> poolConfig = createClusterPoolConfig();
        if (!password.isEmpty()) {
            jedisCluster = new JedisCluster(nodes, timeout, timeout, 5, password, poolConfig);
        } else {
            jedisCluster = new JedisCluster(nodes, timeout, poolConfig);
        }
    }

    private JedisPoolConfig createPoolConfig() {
        JedisPoolConfig poolConfig = new JedisPoolConfig();
        poolConfig.setMaxTotal(50);
        poolConfig.setMaxIdle(20);
        poolConfig.setMinIdle(5);
        poolConfig.setMaxWaitMillis(5000);
        poolConfig.setTestOnBorrow(true);
        poolConfig.setTestOnReturn(false);
        poolConfig.setTestWhileIdle(true);
        poolConfig.setTimeBetweenEvictionRunsMillis(30000);
        poolConfig.setMinEvictableIdleTimeMillis(60000);
        return poolConfig;
    }


    private GenericObjectPoolConfig<Connection> createClusterPoolConfig() {
        GenericObjectPoolConfig<Connection> poolConfig = new GenericObjectPoolConfig<>();
        poolConfig.setMaxTotal(50);
        poolConfig.setMaxIdle(20);
        poolConfig.setMinIdle(5);
        poolConfig.setMaxWaitMillis(5000);
        poolConfig.setTestOnBorrow(true);
        poolConfig.setTestOnReturn(false);
        poolConfig.setTestWhileIdle(true);
        poolConfig.setTimeBetweenEvictionRunsMillis(30000);
        poolConfig.setMinEvictableIdleTimeMillis(60000);
        return poolConfig;
    }

    public boolean isCluster() {
        return "cluster".equals(mode);
    }

    public String getMode() {
        return mode != null ? mode : "standalone";
    }

    public String getRole() {
        return role != null ? role : "master";
    }

    public boolean isSentinel() {
        return "sentinel".equals(mode);
    }

    public boolean isReplication() {
        return "replication".equals(mode);
    }

    public boolean isStandalone() {
        return "standalone".equals(mode);
    }

    public String getRedisVersion() {
        return redisVersion != null ? redisVersion : "unknown";
    }


    public long latencyPing() {
        try {
            return isCluster() ? readClusterNode(this::pingMillis) : execute(this::pingMillis);
        } catch (Exception e) {
            return -1;
        }
    }

    private long pingMillis(Jedis jedis) {
        long start = System.nanoTime();
        jedis.ping();
        return (System.nanoTime() - start) / 1_000_000;
    }


    public Map<String, String> infoSection(String section) {
        return executeOnPrimary(jedis -> parseInfo(section, jedis.info(section)));
    }

    /** CLUSTER INFO 原始应答（仅集群模式），失败返回 null。 */
    public String clusterInfo() {
        if (!isCluster()) return null;
        try {
            return readClusterNode(Jedis::clusterInfo);
        } catch (Exception e) {
            return null;
        }
    }

    /** CLUSTER NODES 原始应答（仅集群模式），失败返回 null。 */
    public String clusterNodesRaw() {
        if (!isCluster()) return null;
        try {
            return readClusterNode(Jedis::clusterNodes);
        } catch (Exception e) {
            return null;
        }
    }


    /** 集群只统计主节点，采集不完整时不把部分结果当作总数。 */
    public Long getSlowLogTotal() {
        LongSummaryStatistics counts = new LongSummaryStatistics();
        boolean isComplete = executeOnAllNodes(jedis -> counts.accept(jedis.slowlogLen()));
        return isComplete && counts.getCount() > 0 ? counts.getSum() : null;
    }

    public void forEachSlowLog(Consumer<Slowlog> consumer) {
        // SLOWLOG GET -1 读取节点当前保留的全部记录，逐节点聚合，避免累积整个集群的原始日志。
        boolean isComplete = executeOnAllNodes(jedis -> jedis.slowlogGet(-1).forEach(consumer));
        if (!isComplete) throw new JedisException("Redis 集群慢日志采集不完整");
    }

    /** 配置页优先展示主节点配置，角色不可读时仍允许查询可用节点。 */
    public Map<String, String> configGet(String pattern) {
        if (!isCluster()) return execute(jedis -> jedis.configGet(pattern));
        ClusterRoles roles = clusterRoles(true);
        Collection<ConnectionPool> pools = roles.masters.isEmpty() ? roles.nodes.values() : roles.masters;
        try (Jedis jedis = borrowFirstAvailable(pools)) {
            return jedis.configGet(pattern);
        }
    }

    public String configGetValue(String key) {
        try {
            return executeOnPrimary(jedis -> {
                Map<String, String> result = jedis.configGet(key);
                return result != null ? result.get(key) : null;
            });
        } catch (Exception e) {
            return null;
        }
    }

    /** 集群模式下向所有节点（含副本）广播 CONFIG SET，任一节点失败抛异常。 */
    public void configSetOnAllNodes(String name, String value) {
        if (!isCluster()) {
            throw new JedisException("configSetOnAllNodes 仅集群模式使用");
        }
        List<String> failed = new ArrayList<>();
        executeOnAllClusterNodesIncludingReplicas(jedis -> {
            try {
                String result = jedis.configSet(name, value);
                if (!"OK".equalsIgnoreCase(result)) {
                    failed.add(name + "=" + value);
                }
            } catch (Exception e) {
                failed.add(name + "=" + value + "（" + (e.getMessage() == null ? e.toString() : e.getMessage()) + "）");
            }
        });
        if (!failed.isEmpty()) {
            throw new JedisException("集群部分节点 CONFIG SET 失败: " + String.join("; ", failed));
        }
    }


    private String nodeRole(Jedis jedis) {
        return parseInfo("Replication", jedis.info("Replication")).getOrDefault("role", "unknown");
    }

    public Map<String, String> nodeHealth() {
        Map<String, String> result = new LinkedHashMap<>();
        if (isCluster()) {
            Map<String, ConnectionPool> nodes = executeWithCluster(JedisCluster::getClusterNodes);
            for (Map.Entry<String, ConnectionPool> entry : nodes.entrySet()) {
                String addr = entry.getKey();
                try (Jedis jedis = new Jedis(entry.getValue().getResource())) {
                    long latency = pingMillis(jedis);
                    String role = nodeRole(jedis);
                    result.put(addr, addr + "|" + role + "|ok|" + latency + "ms");
                } catch (Exception e) {
                    result.put(addr, addr + "|unknown|error|" + e.getMessage());
                }
            }
        } else {
            try {
                long latency = latencyPing();
                String status = latency >= 0 ? "ok" : "error";
                result.put(host + ":" + port, host + ":" + port + "|master|" + status + "|" + (latency >= 0 ? latency + "ms" : "-1"));
            } catch (Exception e) {
                result.put(host + ":" + port, host + ":" + port + "|master|error|" + e.getMessage());
            }
        }
        return result;
    }


    public List<Map.Entry<String, Long>> findBigKeys(int sampleSize) {
        List<Map.Entry<String, Long>> result = new ArrayList<>();
        if (sampleSize <= 0) {
            return result;
        }
        try {
            executeOnAllNodes(jedis -> collectBigKeys(jedis, sampleSize, result));
        } catch (Exception ignored) {
        }
        result.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        return result;
    }

    private void collectBigKeys(Jedis jedis, int sampleSize, List<Map.Entry<String, Long>> result) {
        ScanParams params = new ScanParams();
        params.count(100);
        String cursor = "0";
        int sampled = 0;
        do {
            try {
                ScanResult<String> scanResult = jedis.scan(cursor, params);
                cursor = scanResult.getCursor();
                List<String> keys = scanResult.getResult();
                for (String key : keys) {
                    try {
                        Long usage = jedis.memoryUsage(key);
                        if (usage != null) {
                            synchronized (result) {
                                result.add(new AbstractMap.SimpleEntry<>(key, usage));
                                if (result.size() > sampleSize * 2) {
                                    cursor = "0";
                                    break;
                                }
                            }
                        }
                    } catch (Exception ignored) {
                    }
                    sampled++;
                    if (sampled >= sampleSize * 10) {
                        cursor = "0";
                        break;
                    }
                }
            } catch (Exception e) {
                break;
            }
        } while (!"0".equals(cursor));
    }


    public boolean isVersionAtLeast(String minVersion) {
        String current = getRedisVersion();
        if ("unknown".equals(current)) return true;
        return compareVersions(current, minVersion) >= 0;
    }

    private int compareVersions(String v1, String v2) {
        String[] parts1 = v1.split("\\.");
        String[] parts2 = v2.split("\\.");
        int len = Math.max(parts1.length, parts2.length);
        for (int i = 0; i < len; i++) {
            int p1 = i < parts1.length ? parseVersionPart(parts1[i]) : 0;
            int p2 = i < parts2.length ? parseVersionPart(parts2[i]) : 0;
            if (p1 != p2) return Integer.compare(p1, p2);
        }
        return 0;
    }

    private int parseVersionPart(String part) {
        try {
            return Integer.parseInt(part.split("[^0-9]")[0]);
        } catch (Exception e) {
            return 0;
        }
    }

    public boolean isConnected() {
        if (!connected) return false;
        long now = System.currentTimeMillis();
        if (now - lastHealthCheckTime > HEALTH_CHECK_INTERVAL) {
            try {
                // 节点角色查询失败不代表集群连接已断开。
                if (isCluster()) executeWithCluster(JedisCluster::ping);
                else execute(jedis -> jedis.ping());
                lastHealthCheckTime = now;
                return true;
            } catch (Exception e) {
                connected = false;
                return false;
            }
        }
        return true;
    }


    public <T> T execute(Function<Jedis, T> function) {
        try (Jedis jedis = getJedis()) {
            return function.apply(jedis);
        }
    }

    // 这些查询依赖主节点的配置或复制状态，不能用副本数据代替。
    private <T> T executeOnPrimary(Function<Jedis, T> function) {
        return isCluster() ? executeOnFirstClusterNode(function) : execute(function);
    }

    // PING、版本和集群拓扑查询不依赖角色，避免先为它们探测整个集群。
    private <T> T readClusterNode(Function<Jedis, T> query) {
        try (Jedis jedis = borrowFirstAvailable(executeWithCluster(JedisCluster::getClusterNodes).values())) {
            return query.apply(jedis);
        }
    }

    private Jedis borrowFirstAvailable(Collection<ConnectionPool> pools) {
        JedisException failure = null;
        for (ConnectionPool pool : pools) {
            try {
                return new Jedis(pool.getResource());
            } catch (JedisException e) {
                failure = e;
            }
        }
        if (failure != null) throw failure;
        throw new JedisException("集群无可用节点");
    }

    private boolean executeOnAllNodes(Consumer<Jedis> consumer) {
        if (isCluster()) {
            ClusterRoles roles = clusterRoles(true);
            boolean isComplete = executeOnClusterNodes(consumer, roles.masters);
            return isComplete && roles.isComplete;
        }
        return execute(jedis -> {
            consumer.accept(jedis);
            return true;
        });
    }


    private Jedis getJedis() {
        if (jedisSentinelPool != null) return jedisSentinelPool.getResource();
        if (jedisPool != null) return jedisPool.getResource();
        throw new JedisException("Redis 连接池未初始化");
    }


    public <T> T executeWithCluster(Function<JedisCluster, T> function) {
        JedisCluster cluster = jedisCluster;
        if (cluster == null) {
            throw new JedisException("Redis 集群连接未初始化");
        }
        return function.apply(cluster);
    }


    public void executeOnAllClusterNodes(Consumer<Jedis> consumer) {
        executeOnClusterNodes(consumer, clusterRoles(true).masters);
    }

    // 写操作及其前置扫描必须先确认全部节点的角色，避免对部分主节点执行后误报成功。
    public void executeOnAllMastersOrThrow(Consumer<Jedis> consumer) {
        ClusterRoles roles = clusterRoles(false);
        if (!roles.isComplete) throw new JedisException("无法确认全部 Redis 集群节点角色");
        if (!executeOnClusterNodes(consumer, roles.masters)) {
            throw new JedisException("Redis 集群部分主节点操作失败");
        }
    }


    public void executeOnAllClusterNodesIncludingReplicas(Consumer<Jedis> consumer) {
        executeOnClusterNodes(consumer, executeWithCluster(JedisCluster::getClusterNodes).values());
    }

    private boolean executeOnClusterNodes(Consumer<Jedis> consumer, Collection<ConnectionPool> pools) {
        boolean isComplete = true;
        for (ConnectionPool pool : pools) {
            try (Jedis jedis = new Jedis(pool.getResource())) {
                consumer.accept(jedis);
            } catch (JedisException ignored) {
                // 仅连接/命令失败视为该节点采集不完整；consumer 自身的编程异常向上抛，避免被误报成节点失败
                isComplete = false;
            }
        }
        return isComplete;
    }


    // 连接池变化立即刷新；地址不变的主从切换由缓存过期触发。网络请求不持有实例锁。
    private ClusterRoles clusterRoles(boolean allowSharedTopology) {
        Map<String, ConnectionPool> nodes = executeWithCluster(JedisCluster::getClusterNodes);
        long now = System.currentTimeMillis();
        ClusterRoles cached = cachedRoles;
        if (allowSharedTopology && cached != null && now - cached.readTime < MONITOR_CACHE_MS && cached.nodes.equals(nodes)) {
            return cached;
        }

        // 切换期间其他节点可能仍把旧主列为主节点。写前逐个核实本机角色。
        Map<String, String> topology = allowSharedTopology ? readClusterRoles(nodes.values()) : Collections.emptyMap();
        List<ConnectionPool> masters = new ArrayList<>();
        boolean isComplete = true;
        for (Map.Entry<String, ConnectionPool> node : nodes.entrySet()) {
            String role = topology.get(node.getKey());
            if (role == null) {
                try (Jedis jedis = new Jedis(node.getValue().getResource())) {
                    role = allowSharedTopology ? nodeRole(jedis) : localClusterRole(jedis);
                } catch (JedisException e) {
                    isComplete = false;
                    continue;
                }
            }
            if ("master".equals(role)) masters.add(node.getValue());
            else if (!"slave".equals(role) && !"replica".equals(role)) isComplete = false;
        }
        ClusterRoles roles = new ClusterRoles(nodes, masters, isComplete, now);
        cachedRoles = roles.isComplete ? roles : null;
        return roles;
    }

    private Map<String, String> readClusterRoles(Collection<ConnectionPool> pools) {
        for (ConnectionPool pool : pools) {
            try (Jedis jedis = new Jedis(pool.getResource())) {
                Map<String, String> roles = new HashMap<>();
                for (String line : jedis.clusterNodes().split("\n")) {
                    String[] parts = line.split("\\s+");
                    if (parts.length < 3) continue;
                    String address = parts[1].split("@", 2)[0];
                    if (parts[2].contains("master")) roles.put(address, "master");
                    else if (parts[2].contains("slave")) roles.put(address, "slave");
                }
                return roles;
            } catch (JedisException e) {
                // 单个节点不可用时，尝试从其他节点读取拓扑。
                continue;
            }
        }
        return Collections.emptyMap();
    }

    private String localClusterRole(Jedis jedis) {
        try {
            return nodeRole(jedis);
        } catch (JedisDataException e) {
            // INFO 受限时只信任当前节点的 myself 行，不能用其他节点的视图代替。
            for (String line : jedis.clusterNodes().split("\n")) {
                String[] parts = line.split("\\s+");
                if (parts.length < 3 || !parts[2].contains("myself")) continue;
                if (parts[2].contains("master")) return "master";
                if (parts[2].contains("slave")) return "slave";
            }
            throw e;
        }
    }


    public <T> T executeOnFirstClusterNode(Function<Jedis, T> function) {
        List<ConnectionPool> masters = clusterRoles(true).masters;
        if (masters.isEmpty()) throw new JedisException("集群无可用主节点");
        try (Jedis jedis = new Jedis(masters.get(0).getResource())) {
            return function.apply(jedis);
        }
    }

    public void close() {
        connected = false;
        redisVersion = null;
        cachedRoles = null;
        synchronized (infoLock) {
            if (cachedAggregatedInfo != null && !cachedAggregatedInfo.isDone()) {
                cachedAggregatedInfo.completeExceptionally(new JedisException("Redis 连接已关闭"));
            }
            cachedAggregatedInfo = null;
        }
        try {
            if (jedisPool != null) {
                jedisPool.close();
                jedisPool = null;
            }
        } catch (Exception ignored) {
        }
        try {
            if (jedisSentinelPool != null) {
                jedisSentinelPool.close();
                jedisSentinelPool = null;
            }
        } catch (Exception ignored) {
        }
        JedisCluster cluster = jedisCluster;
        jedisCluster = null;
        try {
            if (cluster != null) cluster.close();
        } catch (Exception ignored) {
        }
    }

    public Map<String, String> parseInfo(String section, String info) {
        Map<String, String> result = new LinkedHashMap<>();
        String[] lines = info.split("\r?\n");
        boolean inSection = false;
        for (String line : lines) {
            if (line.startsWith("# ")) {
                inSection = line.substring(2).trim().equalsIgnoreCase(section);
                continue;
            }
            if (inSection && !line.trim().isEmpty()) {
                int colonIdx = line.indexOf(':');
                if (colonIdx > 0) {
                    result.put(line.substring(0, colonIdx), line.substring(colonIdx + 1));
                }
            }
        }
        return result;
    }

    public Map<String, String> getAggregatedInfo() {
        // 页面和采集器共享同一次查询。锁只保护缓存的替换，不覆盖网络请求或等待。
        CompletableFuture<Map<String, String>> info;
        boolean refresh;
        synchronized (infoLock) {
            long now = System.currentTimeMillis();
            // 从发起查询时计时，避免未完成的慢查询阻塞下一轮采集。
            // 缓存属于请求发出时的进程。不能在收到迟到的 INFO 时才读取启动时间。
            long start = RedisProcessInfo.startTicks(localInfoPid);
            refresh = cachedAggregatedInfo == null || now - cachedAggregatedInfoTime >= MONITOR_CACHE_MS
                    || start != cachedInfoStart;
            if (refresh) {
                cachedInfoStart = start;
                cachedAggregatedInfo = new CompletableFuture<>();
                cachedAggregatedInfoTime = now;
            }
            info = cachedAggregatedInfo;
        }
        if (!refresh) {
            try {
                return info.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new JedisException("等待 Redis INFO 采集中断", e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException) throw (RuntimeException) cause;
                if (cause instanceof Error) throw (Error) cause;
                throw new JedisException("Redis INFO 采集失败", cause);
            }
        }

        try {
            Map<String, String> fresh = new LinkedHashMap<>();
            if (!computeAggregatedInfo(fresh, info)) discardAggregatedInfo(info);
            info.complete(fresh);
            return fresh;
        } catch (RuntimeException | Error e) {
            discardAggregatedInfo(info);
            info.completeExceptionally(e);
            throw e;
        }
    }

    // 唤醒等待者前移除失败或不完整的查询，旧连接的迟到结果不能清除新连接的缓存。
    private void discardAggregatedInfo(CompletableFuture<Map<String, String>> info) {
        synchronized (infoLock) {
            if (cachedAggregatedInfo == info) cachedAggregatedInfo = null;
        }
    }

    private void confirmInfoProcess(CompletableFuture<?> owner, String pid, long requestedAt) {
        if (localInfoPid == null || pid == null || !pid.matches("[0-9]+")) return;
        synchronized (infoLock) {
            if (owner != cachedAggregatedInfo || localInfoPid == null || pid.equals(localInfoPid)) return;
            // 同端口切换进程后，首个 INFO 已包含实际 PID。只有在请求前已启动的进程才能复用这次结果。
            localInfoPid = pid;
            cachedInfoStart = RedisProcessInfo.startTicks(pid);
            if (cachedInfoStart < 0 || cachedInfoStart >= requestedAt) cachedAggregatedInfo = null;
        }
    }

    private boolean computeAggregatedInfo(Map<String, String> aggregated, CompletableFuture<?> owner) {
        if (isCluster()) {
            boolean isComplete = executeOnAllNodes(jedis -> {
                String info = jedis.info();
                try {
                    Map<String, String> serverInfo = parseInfo("Server", info);
                    Map<String, String> clientsInfo = parseInfo("Clients", info);
                    Map<String, String> memoryInfo = parseInfo("Memory", info);
                    Map<String, String> statsInfo = parseInfo("Stats", info);
                    Map<String, String> keyspaceInfo = parseInfo("Keyspace", info);

                    synchronized (aggregated) {
                        if (!aggregated.containsKey("redis_version")) {
                            aggregated.put("redis_version", serverInfo.getOrDefault("redis_version", ""));
                        }
                        long nodeUptime = Long.parseLong(serverInfo.getOrDefault("uptime_in_seconds", "0"));
                        aggregated.merge("uptime_in_seconds", String.valueOf(nodeUptime),
                                (a, b) -> String.valueOf(Math.max(Long.parseLong(a), Long.parseLong(b))));
                        long nodeClients = Long.parseLong(clientsInfo.getOrDefault("connected_clients", "0"));
                        aggregated.merge("connected_clients", String.valueOf(nodeClients),
                                (a, b) -> String.valueOf(Long.parseLong(a) + Long.parseLong(b)));
                        long nodeMem = Long.parseLong(memoryInfo.getOrDefault("used_memory", "0"));
                        aggregated.merge("used_memory", String.valueOf(nodeMem),
                                (a, b) -> String.valueOf(Long.parseLong(a) + Long.parseLong(b)));
                        long nodeRss = Long.parseLong(memoryInfo.getOrDefault("used_memory_rss", "0"));
                        aggregated.merge("used_memory_rss", String.valueOf(nodeRss),
                                (a, b) -> String.valueOf(Long.parseLong(a) + Long.parseLong(b)));
                        double nodeFrag = Double.parseDouble(memoryInfo.getOrDefault("mem_fragmentation_ratio", "0"));
                        aggregated.merge("mem_fragmentation_ratio", String.valueOf(nodeFrag),
                                (a, b) -> String.valueOf(Math.max(Double.parseDouble(a), Double.parseDouble(b))));
                        long nodeOps = Long.parseLong(statsInfo.getOrDefault("instantaneous_ops_per_sec", "0"));
                        aggregated.merge("instantaneous_ops_per_sec", String.valueOf(nodeOps),
                                (a, b) -> String.valueOf(Long.parseLong(a) + Long.parseLong(b)));
                        long nodeRejected = Long.parseLong(statsInfo.getOrDefault("rejected_connections", "0"));
                        aggregated.merge("rejected_connections", String.valueOf(nodeRejected),
                                (a, b) -> String.valueOf(Long.parseLong(a) + Long.parseLong(b)));
                        long nodeBlocked = Long.parseLong(clientsInfo.getOrDefault("blocked_clients", "0"));
                        aggregated.merge("blocked_clients", String.valueOf(nodeBlocked),
                                (a, b) -> String.valueOf(Long.parseLong(a) + Long.parseLong(b)));
                        long nodePubsub = Long.parseLong(clientsInfo.getOrDefault("pubsub_channels", "0"));
                        aggregated.merge("pubsub_channels", String.valueOf(nodePubsub),
                                (a, b) -> String.valueOf(Long.parseLong(a) + Long.parseLong(b)));
                        long nodeHits = Long.parseLong(statsInfo.getOrDefault("keyspace_hits", "0"));
                        aggregated.merge("keyspace_hits", String.valueOf(nodeHits),
                                (a, b) -> String.valueOf(Long.parseLong(a) + Long.parseLong(b)));
                        long nodeMisses = Long.parseLong(statsInfo.getOrDefault("keyspace_misses", "0"));
                        aggregated.merge("keyspace_misses", String.valueOf(nodeMisses),
                                (a, b) -> String.valueOf(Long.parseLong(a) + Long.parseLong(b)));
                        long nodeExpired = Long.parseLong(statsInfo.getOrDefault("expired_keys", "0"));
                        aggregated.merge("expired_keys", String.valueOf(nodeExpired),
                                (a, b) -> String.valueOf(Long.parseLong(a) + Long.parseLong(b)));
                        long nodeEvicted = Long.parseLong(statsInfo.getOrDefault("evicted_keys", "0"));
                        aggregated.merge("evicted_keys", String.valueOf(nodeEvicted),
                                (a, b) -> String.valueOf(Long.parseLong(a) + Long.parseLong(b)));
                        for (String val : keyspaceInfo.values()) {
                            for (String part : val.split(",")) {
                                if (part.startsWith("keys=")) {
                                    aggregated.merge("total_keys", part.substring(5),
                                            (a, b) -> String.valueOf(Long.parseLong(a) + Long.parseLong(b)));
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            });

            long memBytes = aggregated.containsKey("used_memory") ? Long.parseLong(aggregated.get("used_memory")) : 0;
            aggregated.put("used_memory_human", formatBytes(memBytes));

            long totalHits = aggregated.containsKey("keyspace_hits") ? Long.parseLong(aggregated.get("keyspace_hits")) : 0;
            long totalMisses = aggregated.containsKey("keyspace_misses") ? Long.parseLong(aggregated.get("keyspace_misses")) : 0;
            long totalOps = totalHits + totalMisses;
            aggregated.put("hit_rate", totalOps > 0 ? String.format("%.2f", totalHits * 100.0 / totalOps) : "0");

            aggregated.putIfAbsent("redis_version", "");
            aggregated.putIfAbsent("uptime_in_seconds", "0");
            aggregated.putIfAbsent("connected_clients", "0");
            aggregated.putIfAbsent("used_memory_human", "-");
            aggregated.putIfAbsent("used_memory_rss", "0");
            aggregated.putIfAbsent("mem_fragmentation_ratio", "0");
            aggregated.putIfAbsent("total_keys", "0");
            aggregated.putIfAbsent("instantaneous_ops_per_sec", "0");
            aggregated.putIfAbsent("rejected_connections", "0");
            aggregated.putIfAbsent("blocked_clients", "0");
            aggregated.putIfAbsent("pubsub_channels", "0");
            aggregated.putIfAbsent("expired_keys", "0");
            aggregated.putIfAbsent("evicted_keys", "0");
            aggregated.putIfAbsent("keyspace_hits", "0");
            aggregated.putIfAbsent("keyspace_misses", "0");
            return isComplete;
        } else {
            return execute(jedis -> {
                long requestedAt = localInfoPid == null ? -1 : RedisProcessInfo.uptimeTicks();
                String info = jedis.info();
                Map<String, String> serverInfo = parseInfo("Server", info);
                confirmInfoProcess(owner, serverInfo.get("process_id"), requestedAt);
                Map<String, String> clientsInfo = parseInfo("Clients", info);
                Map<String, String> memoryInfo = parseInfo("Memory", info);
                Map<String, String> statsInfo = parseInfo("Stats", info);
                Map<String, String> keyspaceInfo = parseInfo("Keyspace", info);
                long totalKeys = 0;
                for (String val : keyspaceInfo.values()) {
                    for (String part : val.split(",")) {
                        if (part.startsWith("keys=")) totalKeys += Long.parseLong(part.substring(5));
                    }
                }
                aggregated.put("redis_version", serverInfo.getOrDefault("redis_version", ""));
                aggregated.put("uptime_in_seconds", serverInfo.getOrDefault("uptime_in_seconds", "0"));
                aggregated.put("connected_clients", clientsInfo.getOrDefault("connected_clients", "0"));
                aggregated.put("used_memory", memoryInfo.getOrDefault("used_memory", "0"));
                aggregated.put("used_memory_human", memoryInfo.getOrDefault("used_memory_human", ""));
                aggregated.put("used_memory_rss", memoryInfo.getOrDefault("used_memory_rss", "0"));
                aggregated.put("mem_fragmentation_ratio", memoryInfo.getOrDefault("mem_fragmentation_ratio", "0"));
                aggregated.put("total_keys", String.valueOf(totalKeys));
                long hitVal = Long.parseLong(statsInfo.getOrDefault("keyspace_hits", "0"));
                long missVal = Long.parseLong(statsInfo.getOrDefault("keyspace_misses", "0"));
                long total = hitVal + missVal;
                aggregated.put("hit_rate", total > 0 ? String.format("%.2f", hitVal * 100.0 / total) : "0");
                aggregated.put("instantaneous_ops_per_sec", statsInfo.getOrDefault("instantaneous_ops_per_sec", "0"));
                aggregated.put("rejected_connections", statsInfo.getOrDefault("rejected_connections", "0"));
                aggregated.put("blocked_clients", clientsInfo.getOrDefault("blocked_clients", "0"));
                aggregated.put("pubsub_channels", clientsInfo.getOrDefault("pubsub_channels", "0"));
                aggregated.put("expired_keys", statsInfo.getOrDefault("expired_keys", "0"));
                aggregated.put("evicted_keys", statsInfo.getOrDefault("evicted_keys", "0"));
                aggregated.put("keyspace_hits", String.valueOf(hitVal));
                aggregated.put("keyspace_misses", String.valueOf(missVal));
                return true;
            });
        }
    }

    public static String formatBytes(long bytes) {
        if (bytes < 0) return "0 B";
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.2f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.2f MB", bytes / (1024.0 * 1024));
        return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }
}
