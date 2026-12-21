package qingzhou.app.redis.service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

import qingzhou.api.ChartType;
import qingzhou.api.FieldType;
import qingzhou.api.action.Monitor;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;
import qingzhou.app.redis.RedisApp;
import qingzhou.app.redis.RedisModelBase;
import qingzhou.app.redis.store.model.AlertRecord;
import qingzhou.app.redis.util.RedisUtil;

@Model(code = "dashboard", icon = "Odometer", menu = "redis-monitor", order = 1, roles = "viewer,operator,admin",
        name = {"监控面板", "en:Dashboard"},
        info = {"Redis 服务器核心指标监控面板。", "en:Redis server key metrics dashboard."})
public class Dashboard extends RedisModelBase implements Monitor {

    @ModelField(field_type = FieldType.monitor, name = {"统计时间", "en:Stats Time"},
            info = {"数据采集时间", "en:Data collection time"})
    public String statsTime;

    @ModelField(field_type = FieldType.monitor, name = {"Redis 版本", "en:Redis Version"},
            info = {"Redis 服务器版本号", "en:Redis server version"})
    public String redisVersion;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, name = {"运行时长(天)", "en:Uptime(days)"},
            info = {"Redis 服务器运行时长", "en:Redis server uptime"})
    public String uptime;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "clients", name = {"连接数", "en:Connected Clients"},
            info = {"当前连接的客户端数量", "en:Number of connected clients"})
    public String connectedClients;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "clients", name = {"阻塞客户端数", "en:Blocked Clients"},
            info = {"阻塞中的客户端数量", "en:Number of blocked clients"})
    public String blockedClients;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "clients",
            name = {"拒绝连接数", "en:Rejected Connections"},
            info = {"因超过 maxclients 被拒绝的连接数", "en:Connections rejected due to maxclients"})
    public String rejectedConnections;

    @ModelField(field_type = FieldType.monitor, chart_type = ChartType.stat, group = "memory", name = {"已用内存", "en:Used Memory"},
            info = {"Redis 分配的已用内存（可读）", "en:Used memory in human readable format"})
    public String usedMemoryHuman;

    @ModelField(field_type = FieldType.monitor, chart_type = ChartType.stat, group = "memory", name = {"物理内存", "en:RSS Memory"},
            info = {"操作系统分配给 Redis 的物理内存（自动转换 MB/GB）", "en:Physical memory allocated by OS"})
    public String usedMemoryRss;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "memory", name = {"内存碎片率", "en:Fragmentation Ratio"},
            info = {"内存碎片率（used_memory_rss / used_memory）", "en:Memory fragmentation ratio"})
    public String memFragmentationRatio;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "keys", name = {"Key 总数", "en:Total Keys"},
            info = {"所有数据库中的 Key 总数", "en:Total number of keys across all databases"})
    public String totalKeys;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "quality", name = {"命中率(%)", "en:Hit Rate(%)"},
            info = {"缓存命中率（keyspace_hits / total_ops）", "en:Cache hit rate"})
    public String hitRate;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "ops", name = {"每秒操作数", "en:Ops/Sec"},
            info = {"每秒执行的操作数", "en:Number of operations per second"})
    public String opsPerSec;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "keys", name = {"过期 Key 数", "en:Expired Keys"},
            info = {"已过期的 Key 数量", "en:Number of expired keys"})
    public String expiredKeys;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "keys", name = {"驱逐 Key 数", "en:Evicted Keys"},
            info = {"因内存不足被驱逐的 Key 数量", "en:Number of evicted keys due to maxmemory"})
    public String evictedKeys;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "keys", name = {"命中次数", "en:Keyspace Hits"},
            info = {"缓存命中次数", "en:Number of successful key lookups"})
    public String keyspaceHits;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "keys", name = {"未命中次数", "en:Keyspace Misses"},
            info = {"缓存未命中次数", "en:Number of failed key lookups"})
    public String keyspaceMisses;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "clients", name = {"Pubsub 通道数", "en:Pubsub Channels"},
            info = {"当前 Pubsub 通道数", "en:Current pubsub channels"})
    public String pubsubChannels;

    @ModelField(field_type = FieldType.monitor, group = "replication", name = {"角色", "en:Role"},
            info = {"当前节点角色（主/从）", "en:Node role (master/replica)"})
    public String replRole;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "replication",
            name = {"已连接从节点数", "en:Connected Replicas"},
            info = {"已连接的从节点数量（主节点）", "en:Number of connected replicas (master)"})
    public String replConnectedSlaves;

    @ModelField(field_type = FieldType.monitor, group = "replication", name = {"主从链路", "en:Link Status"},
            info = {"主从复制链路状态（从节点）", "en:Replication link status (replica)"})
    public String replMasterLinkStatus;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "replication",
            name = {"复制延迟(秒)", "en:Replication Lag(s)"},
            info = {"从节点距上次主节点同步的秒数（从节点）", "en:Seconds since last sync from master (replica)"})
    public String replMasterLastIoAgo;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "replication",
            name = {"复制偏移量", "en:Replication Offset"},
            info = {"主从复制偏移量", "en:Replication offset"})
    public String replOffset;

    @ModelField(field_type = FieldType.monitor, group = "cluster", name = {"集群状态", "en:Cluster State"},
            info = {"集群状态（ok / fail）", "en:Cluster state (ok/fail)"})
    public String clusterState;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "cluster",
            name = {"集群节点数", "en:Known Nodes"},
            info = {"集群已知节点数", "en:Known nodes in cluster"})
    public String clusterKnownNodes;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "cluster",
            name = {"集群主分片数", "en:Cluster Size"},
            info = {"集群主分片（master）数量", "en:Number of masters in cluster"})
    public String clusterSize;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "cluster",
            name = {"已分配槽数", "en:Assigned Slots"},
            info = {"已分配槽位数量", "en:Number of assigned slots"})
    public String clusterSlotsAssigned;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "cluster",
            name = {"正常槽数", "en:OK Slots"},
            info = {"处于正常状态的槽位数量", "en:Number of slots in OK state"})
    public String clusterSlotsOk;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "alerts",
            name = {"未确认告警", "en:Unconfirmed Alerts"},
            info = {"当前未确认的告警条数", "en:Number of unconfirmed alerts"})
    public String alertCount;

    @ModelField(field_type = FieldType.monitor, group = "alerts",
            color = {"严重:#F56C6C", "警告:#E6A23C"},
            name = {"最高告警级别", "en:Highest Alert Level"},
            info = {"当前未确认告警的最高级别", "en:Highest level among unconfirmed alerts"})
    public String alertMaxLevel;

    @Override
    public Map<String, String> monitor(String id) throws Exception {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("statsTime", LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));

        RedisUtil util = getRedisUtil();
        Map<String, String> info = util.getAggregatedInfo();
        fillBaseMetrics(data, info);
        fillAlertSummary(data);

        data.put("redisVersion", info.getOrDefault("redis_version", "-"));
        long uptimeSec = Long.parseLong(info.getOrDefault("uptime_in_seconds", "0"));
        data.put("uptime", String.format("%.1f", uptimeSec / 86400.0));
        data.put("blockedClients", info.getOrDefault("blocked_clients", "0"));
        data.put("rejectedConnections", info.getOrDefault("rejected_connections", "0"));
        data.put("usedMemoryHuman", info.getOrDefault("used_memory_human", "-"));
        data.put("usedMemoryRss", RedisUtil.formatBytes(Long.parseLong(info.getOrDefault("used_memory_rss", "0"))));
        data.put("memFragmentationRatio", info.getOrDefault("mem_fragmentation_ratio", "0"));
        data.put("opsPerSec", info.getOrDefault("instantaneous_ops_per_sec", "0"));
        data.put("expiredKeys", info.getOrDefault("expired_keys", "0"));
        data.put("evictedKeys", info.getOrDefault("evicted_keys", "0"));
        data.put("keyspaceHits", info.getOrDefault("keyspace_hits", "0"));
        data.put("keyspaceMisses", info.getOrDefault("keyspace_misses", "0"));
        data.put("pubsubChannels", info.getOrDefault("pubsub_channels", "0"));

        // 按形态补充：单机不出现复制组；集群出现集群组；主从/哨兵出现复制组
        String topology = RedisApp.getCurrentTopology();
        if (topology != null && !"standalone".equals(topology)) {
            fillReplication(data, util);
        }
        if ("cluster".equals(topology)) {
            fillCluster(data, util);
        }

        return data;
    }

    private void fillAlertSummary(Map<String, String> data) {
        int unconfirmed = 0;
        int maxSeverity = 0;
        for (AlertRecord record : RedisApp.getAlertStore().getRecords()) {
            if (!"未确认".equals(record.getStatus())) {
                continue;
            }
            unconfirmed++;
            maxSeverity = Math.max(maxSeverity, severity(record.getLevel()));
        }
        data.put("alertCount", String.valueOf(unconfirmed));
        data.put("alertMaxLevel", unconfirmed > 0 ? levelName(maxSeverity) : "无");
    }

    private static int severity(String level) {
        if ("严重".equals(level)) return 3;
        if ("警告".equals(level)) return 2;
        if ("提示".equals(level)) return 1;
        return 0;
    }

    private static String levelName(int severity) {
        switch (severity) {
            case 3: return "严重";
            case 2: return "警告";
            case 1: return "提示";
            default: return "";
        }
    }

    private void fillReplication(Map<String, String> data, RedisUtil util) {
        try {
            Map<String, String> repl = util.infoSection("replication");
            String role = repl.get("role");
            if (role == null) return;
            data.put("replRole", role);
            if ("master".equals(role)) {
                put(data, "replConnectedSlaves", repl.get("connected_slaves"));
                put(data, "replOffset", repl.get("master_repl_offset"));
            } else {
                put(data, "replMasterLinkStatus", repl.get("master_link_status"));
                put(data, "replMasterLastIoAgo", repl.get("master_last_io_seconds_ago"));
                put(data, "replOffset", repl.get("slave_repl_offset"));
            }
        } catch (Exception ignored) {
        }
    }

    private void fillCluster(Map<String, String> data, RedisUtil util) {
        String clusterInfo = util.clusterInfo();
        if (clusterInfo == null) return;
        put(data, "clusterState", kv(clusterInfo, "cluster_state"));
        put(data, "clusterKnownNodes", kv(clusterInfo, "cluster_known_nodes"));
        put(data, "clusterSize", kv(clusterInfo, "cluster_size"));
        put(data, "clusterSlotsAssigned", kv(clusterInfo, "cluster_slots_assigned"));
        put(data, "clusterSlotsOk", kv(clusterInfo, "cluster_slots_ok"));
    }

    private static void put(Map<String, String> data, String key, String value) {
        if (value != null) data.put(key, value);
    }

    private static String kv(String info, String key) {
        for (String line : info.split("\\r?\\n")) {
            if (line.startsWith(key + ":")) {
                return line.substring(key.length() + 1).trim();
            }
        }
        return null;
    }
}
