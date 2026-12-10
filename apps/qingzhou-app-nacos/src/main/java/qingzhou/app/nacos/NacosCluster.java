package qingzhou.app.nacos;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

import qingzhou.api.InputType;
import qingzhou.api.action.Page;
import qingzhou.api.action.Show;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;

@Model(code = "nacos-cluster", order = 5, icon = "Connection",
        name = {"集群节点", "en:Cluster Nodes"}, info = {"Nacos集群成员与Raft状态", "en:Nacos cluster members and raft state"})
public class NacosCluster extends NacosModelBase implements Page, Show {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @ModelField(id = true, name = {"节点地址", "en:Address"}, info = {"ip:port", "en:ip:port"}, list = true)
    public String address;
    @ModelField(name = {"IP", "en:IP"}, info = {"节点 IP", "en:Node IP"}, list = true)
    public String ip;
    @ModelField(name = {"端口", "en:Port"}, info = {"服务端口", "en:Service port"}, list = true)
    public String port;
    @ModelField(name = {"状态", "en:State"}, info = {"UP 表示节点可用", "en:UP means available"}, list = true)
    public String state;
    @ModelField(name = {"版本", "en:Version"}, info = {"节点 Nacos 版本", "en:Nacos version"}, list = true)
    public String version;
    @ModelField(name = {"Raft 端口", "en:Raft Port"}, info = {"节点间 Raft 通信端口", "en:Raft port"}, list = true)
    public String raftPort;
    @ModelField(name = {"Raft 主节点", "en:Raft Leader"}, info = {"命名空间元数据的 Raft leader", "en:Raft leader"}, list = true)
    public String raftLeader;
    @ModelField(name = {"访问失败次数", "en:Fail Access"}, info = {"集群内探测失败次数", "en:Failed access count"}, list = true)
    public String failAccessCnt;
    @ModelField(name = {"最后刷新时间", "en:Last Refresh"}, info = {"节点状态最后刷新时间", "en:Last refresh time"}, list = true)
    public String lastRefreshTime;
    @ModelField(name = {"扩展信息", "en:Extend Info"}, info = {"节点上报的完整扩展信息(JSON)", "en:Extend info in JSON"}, show = true, input_type = InputType.textarea)
    public String extendInfo;

    @Override
    public List<String[]> page(int pageNum, int pageSize, Map<String, String> query, String[] listFields) {
        try {
            List<Object> nodes = getNacosApi().getClusterNodes();
            List<Map<String, String>> items = new ArrayList<>();
            if (nodes != null) {
                for (Object nodeObj : nodes) {
                    Map<String, Object> node = asMap(nodeObj);
                    if (node != null) items.add(toItem(node));
                }
            }
            return toRows(items, listFields);
        } catch (Exception e) {
            logError("Nacos cluster nodes query failed", e);
            return Collections.emptyList();
        }
    }

    @Override
    public int total(Map<String, String> query) {
        try {
            List<Object> nodes = getNacosApi().getClusterNodes();
            return nodes == null ? 0 : nodes.size();
        } catch (Exception e) {
            logError("Nacos cluster nodes query failed", e);
            return 0;
        }
    }

    @Override
    public boolean contains(String id) {
        try {
            List<Object> nodes = getNacosApi().getClusterNodes();
            if (nodes != null) {
                for (Object nodeObj : nodes) {
                    Map<String, Object> node = asMap(nodeObj);
                    if (node != null && id.equals(addressOf(node))) return true;
                }
            }
        } catch (Exception e) {
            logError("Nacos cluster nodes query failed", e);
        }
        return false;
    }

    @Override
    public Map<String, String> show(String id) {
        Map<String, String> result = new LinkedHashMap<>();
        result.put("address", id);
        try {
            List<Object> nodes = getNacosApi().getClusterNodes();
            if (nodes != null) {
                for (Object nodeObj : nodes) {
                    Map<String, Object> node = asMap(nodeObj);
                    if (node == null || !id.equals(addressOf(node))) continue;
                    result.putAll(toItem(node));
                    Object extend = node.get("extendInfo");
                    if (extend != null) {
                        result.put("extendInfo", getAppContext().getService(qingzhou.json.Json.class).toJson(extend));
                    }
                    break;
                }
            }
        } catch (Exception e) {
            logError("Nacos cluster nodes query failed", e);
        }
        return result;
    }

    private Map<String, String> toItem(Map<String, Object> node) {
        Map<String, String> item = new LinkedHashMap<>();
        item.put("address", addressOf(node));
        item.put("ip", stringOf(node, "ip"));
        item.put("port", stringOf(node, "port"));
        item.put("state", stringOf(node, "state"));
        item.put("failAccessCnt", stringOf(node, "failAccessCnt"));

        Map<String, Object> extend = asMap(node.get("extendInfo"));
        if (extend != null) {
            item.put("version", stringOf(extend, "version"));
            item.put("raftPort", stringOf(extend, "raftPort"));
            item.put("raftLeader", leaderOf(extend));
            item.put("lastRefreshTime", formatTime(extend.get("lastRefreshTime")));
        }
        return item;
    }

    /**
     * 地址优先用节点自报的 address，缺失时按 ip:port 拼装。
     */
    private String addressOf(Map<String, Object> node) {
        String address = stringOf(node, "address");
        if (!address.isEmpty()) return address;
        return stringOf(node, "ip") + ":" + stringOf(node, "port");
    }

    /**
     * Raft leader 取命名空间元数据分组的 leader：它决定配置/服务元数据写入的落点。
     */
    private String leaderOf(Map<String, Object> extend) {
        Map<String, Object> raftMeta = asMap(extend.get("raftMetaData"));
        Map<String, Object> metaMap = raftMeta == null ? null : asMap(raftMeta.get("metaDataMap"));
        Map<String, Object> namingMeta = metaMap == null ? null : asMap(metaMap.get("naming_service_metadata"));
        return namingMeta == null ? "" : stringOf(namingMeta, "leader");
    }

    private String formatTime(Object millis) {
        if (!(millis instanceof Number)) return "";
        long value = ((Number) millis).longValue();
        if (value <= 0) return "";
        return TIME.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(value), ZoneId.systemDefault()));
    }
}
