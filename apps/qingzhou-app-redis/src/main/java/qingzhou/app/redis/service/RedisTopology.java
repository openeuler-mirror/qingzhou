package qingzhou.app.redis.service;

import java.util.*;

import qingzhou.api.Request;
import qingzhou.api.action.Page;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelAction;
import qingzhou.api.annotations.ModelField;
import qingzhou.app.redis.RedisApp;
import qingzhou.app.redis.RedisModelBase;
import qingzhou.app.redis.util.CapabilityUtil;
import qingzhou.app.redis.util.RedisUtil;

@Model(code = "redisTopology", icon = "Share", menu = "redis-ops", order = 2, roles = "viewer,operator,admin",
        name = {"拓扑视图", "en:Topology"},
        info = {"按当前实例的部署形态展示单机 / 复制链 / 哨兵监控关系 / 集群分片-槽-节点。",
                "en:Topology view by deployment form: standalone / replication chain / sentinel monitors / cluster shards."})
public class RedisTopology extends RedisModelBase implements Page {

    @ModelField(id = true, list = true, readonly = true, name = {"序号", "en:No"},
            info = {"行序号", "en:Row index"})
    public String id;

    @ModelField(list = true, name = {"节点", "en:Node"},
            info = {"节点地址", "en:Node address"})
    public String node;

    @ModelField(list = true,
            options = {"master", "replica", "sentinel", "node"},
            color = {"master:#F56C6C", "replica:#E6A23C", "sentinel:#909399", "node:#409EFF"},
            name = {"角色", "en:Role"},
            info = {"节点角色", "en:Node role"})
    public String role;

    @ModelField(list = true, name = {"槽位/详情", "en:Slots/Detail"},
            info = {"槽位范围或复制详情", "en:Slot range or replication detail"})
    public String slots;

    @ModelField(list = true, name = {"关联主节点", "en:Master"},
            info = {"所属主节点或监控关系", "en:Associated master or monitor relation"})
    public String master;

    @ModelField(list = true, name = {"状态", "en:Status"},
            info = {"链路/节点状态", "en:Link or node status"})
    public String status;

    @Override
    public List<String[]> page(int pageNum, int pageSize, Map<String, String> query, String[] listFields) throws Exception {
        List<Map<String, String>> rows = new ArrayList<>();
        RedisUtil util = RedisApp.getRedisUtil();
        if (util != null && util.isConnected()) {
            String topology = RedisApp.getCurrentTopology();
            if ("cluster".equals(topology)) {
                clusterRows(util, rows);
            } else if ("replication".equals(topology)) {
                replicationRows(util, rows);
            } else if ("sentinel".equals(topology)) {
                sentinelRows(rows);
            } else {
                rows.add(row(rows, selfAddress(), "master", "-", "-", "-"));
            }
        }

        List<String[]> result = new ArrayList<>();
        for (Map<String, String> row : rows) {
            result.add(project(row, listFields));
        }
        return result;
    }

    @Override
    public int total(Map<String, String> query) {
        return -1; // 拓扑表数据量小，不分页
    }

    @Override
    public boolean contains(String id) {
        return id != null && id.startsWith("n");
    }

    @ModelAction(name = {"提升为主", "en:Promote to Master"},
            display = "topology==replication&role==replica",
            info = {"当前从节点脱离主从关系，提升为主节点（REPLICAOF NO ONE）", "en:Promote replica to master (REPLICAOF NO ONE)"},
            list_head = true, roles = "admin",
            confirm = {"确认将该从节点提升为主节点？", "en:Confirm promoting this replica to master?"})
    public void promoteToMaster(Request request) throws Exception {
        requireCurrentInstance();
        CapabilityUtil.requireNonCluster("提升为主");
        if (!CapabilityUtil.isReplica()) {
            throw new Exception("当前节点不是从节点（role=" + getRedisUtil().getRole() + "），无需提升");
        }
        getRedisUtil().execute(jedis -> {
            jedis.slaveofNoOne();
            return null;
        });
    }

    @ModelAction(name = {"故障转移", "en:Failover"},
            display = "topology==replication&role==master",
            info = {"触发主节点优雅故障转移，由从节点接管（需 Redis 6.2+ 且至少一个从节点）", "en:Trigger graceful failover (Redis 6.2+)"},
            list_head = true, roles = "admin",
            confirm = {"确认触发故障转移？", "en:Confirm triggering failover?"})
    public void failover(Request request) throws Exception {
        requireCurrentInstance();
        CapabilityUtil.requireNonCluster("故障转移");
        CapabilityUtil.requireVersion("6.2", "故障转移");
        CapabilityUtil.requireMaster("故障转移");
        getRedisUtil().execute(jedis -> {
            jedis.failover();
            return null;
        });
    }

    @ModelAction(name = {"集群故障转移", "en:Cluster Failover"},
            display = "topology==cluster&role==replica",
            info = {"当前从节点接管其主节点（CLUSTER FAILOVER）", "en:Replica takes over its master (CLUSTER FAILOVER)"},
            list_head = true, roles = "admin",
            confirm = {"确认触发集群故障转移？", "en:Confirm triggering cluster failover?"})
    public void clusterFailover(Request request) throws Exception {
        requireCurrentInstance();
        CapabilityUtil.requireCluster("集群故障转移");
        if (!CapabilityUtil.isReplica()) {
            throw new Exception("集群故障转移需在当前从节点执行，当前角色 " + getRedisUtil().getRole());
        }
        getRedisUtil().executeOnFirstClusterNode(jedis -> {
            jedis.clusterFailover();
            return null;
        });
    }

    private void clusterRows(RedisUtil util, List<Map<String, String>> rows) {
        String raw = util.clusterNodesRaw();
        if (raw == null) return;

        Map<String, String> idToAddr = new LinkedHashMap<>();
        List<String[]> lines = new ArrayList<>();
        for (String line : raw.split("\\n")) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 8) continue;
            idToAddr.put(parts[0], parts[1].split("@")[0]);
            lines.add(parts);
        }
        for (String[] parts : lines) {
            String addr = parts[1].split("@")[0];
            boolean replica = parts[2].contains("slave");
            String role = replica ? "replica" : "master";
            String master = replica ? idToAddr.getOrDefault(parts[3], parts[3]) : "-";
            String slots = replica ? "-" : join(parts, 8);
            String status = parts[2].contains("fail") ? "fail" : parts[7];
            rows.add(row(rows, addr, role, slots, master, status));
        }
    }

    private void replicationRows(RedisUtil util, List<Map<String, String>> rows) {
        Map<String, String> repl;
        try {
            repl = util.infoSection("replication");
        } catch (Exception e) {
            return;
        }
        String role = repl.get("role");
        String self = selfAddress();
        if (!"slave".equals(role)) {
            rows.add(row(rows, self, "master", "-", "-", "在线"));
            for (Map.Entry<String, String> entry : repl.entrySet()) {
                if (entry.getKey().matches("slave\\d+")) {
                    String node = field(entry.getValue(), "ip") + ":" + field(entry.getValue(), "port");
                    String lag = field(entry.getValue(), "lag");
                    rows.add(row(rows, node, "replica", "lag=" + lag, self, field(entry.getValue(), "state")));
                }
            }
        } else {
            String master = repl.get("master_host") + ":" + repl.get("master_port");
            String offset = repl.get("slave_repl_offset");
            rows.add(row(rows, self, "replica", "offset=" + offset, master, repl.get("master_link_status")));
            rows.add(row(rows, master, "master", "-", "-", "-"));
        }
    }

    private void sentinelRows(List<Map<String, String>> rows) {
        String current = RedisApp.getCurrentInstanceName();
        Map<String, String> config = current != null ? RedisApp.getInstances().get(current) : null;
        if (config == null) return;
        String host = config.getOrDefault("host", "127.0.0.1");
        String serverIp = config.getOrDefault("serverIp", "");
        if ("127.0.0.1".equals(host) && !serverIp.isEmpty()) {
            host = serverIp;
        }
        String master = host + ":" + config.getOrDefault("port", "6379");
        String masterName = config.getOrDefault("sentinelMaster", "");
        rows.add(row(rows, master, "master", masterName, "-", "-"));
        for (String addr : config.getOrDefault("nodes", "").split("\\n")) {
            addr = addr.trim();
            if (!addr.isEmpty()) rows.add(row(rows, addr, "sentinel", masterName, master, "-"));
        }
    }

    private void requireCurrentInstance() throws Exception {
        if (RedisApp.getCurrentInstanceName() == null) {
            throw new Exception("请先在实例管理中选择并切换到目标实例");
        }
    }

    private String selfAddress() {
        String current = RedisApp.getCurrentInstanceName();
        Map<String, String> config = current != null ? RedisApp.getInstances().get(current) : null;
        if (config == null) return "-";
        String host = config.getOrDefault("host", "127.0.0.1");
        String serverIp = config.getOrDefault("serverIp", "");
        if ("127.0.0.1".equals(host) && !serverIp.isEmpty()) {
            host = serverIp;
        }
        return host + ":" + config.getOrDefault("port", "6379");
    }

    private Map<String, String> row(List<Map<String, String>> rows, String node, String role,
                                    String slots, String master, String status) {
        Map<String, String> row = new LinkedHashMap<>();
        row.put("id", "n" + rows.size());
        row.put("node", node);
        row.put("role", role);
        row.put("slots", slots == null ? "-" : slots);
        row.put("master", master == null ? "-" : master);
        row.put("status", status == null ? "-" : status);
        return row;
    }

    private static String field(String value, String key) {
        if (value == null) return "";
        for (String part : value.split(",")) {
            int eq = part.indexOf('=');
            if (eq > 0 && key.equals(part.substring(0, eq).trim())) {
                return part.substring(eq + 1).trim();
            }
        }
        return "";
    }

    private static String join(String[] parts, int from) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < parts.length; i++) {
            if (sb.length() > 0) sb.append(",");
            sb.append(parts[i]);
        }
        return sb.length() == 0 ? "-" : sb.toString();
    }

    private String[] project(Map<String, String> row, String[] listFields) {
        String[] values = new String[listFields.length];
        for (int i = 0; i < listFields.length; i++) {
            values[i] = row.getOrDefault(listFields[i], "");
        }
        return values;
    }
}
