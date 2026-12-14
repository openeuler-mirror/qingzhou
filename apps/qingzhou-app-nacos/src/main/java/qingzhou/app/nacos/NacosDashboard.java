package qingzhou.app.nacos;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

import qingzhou.api.ChartType;
import qingzhou.api.FieldType;
import qingzhou.api.action.Monitor;
import qingzhou.api.action.Show;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;

@Model(code = "nacos-dashboard", order = 1, icon = "HomeFilled",
        name = {"Nacos仪表盘", "en:Nacos Dashboard"}, info = {"Nacos服务概览与运行指标监控", "en:Nacos overview and runtime metrics"})
public class NacosDashboard extends NacosModelBase implements Show, Monitor {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String BASIC = "基础信息";
    private static final String SCALE = "规模统计";
    private static final String RUNTIME = "运行指标";
    private static final String CLUSTER = "集群状态";

    @ModelField(id = true, name = {"编号", "en:ID"}, field_type = FieldType.monitor)
    public String id;

    @ModelField(field_type = FieldType.monitor, group = BASIC, name = {"统计时间", "en:Stats Time"},
            info = {"本次指标采集时间", "en:Metrics collection time"})
    public String statsTime;

    @ModelField(field_type = FieldType.monitor, group = BASIC, name = {"服务地址", "en:Server Address"},
            info = {"本实例管理的 Nacos 地址", "en:Managed Nacos address"})
    public String serverAddr;

    @ModelField(field_type = FieldType.monitor, group = BASIC, name = {"安装路径", "en:Install Path"},
            info = {"探测到的安装目录，用于区分同机多个 Nacos", "en:Detected install path"})
    public String path;

    @ModelField(field_type = FieldType.monitor, group = BASIC, name = {"版本", "en:Version"},
            info = {"Nacos 服务端版本", "en:Nacos server version"})
    public String version;

    @ModelField(field_type = FieldType.monitor, group = BASIC, name = {"运行模式", "en:Server Mode"},
            info = {"standalone 单机 / cluster 集群", "en:standalone or cluster"})
    public String serverMode;

    @ModelField(field_type = FieldType.monitor, group = BASIC, name = {"鉴权", "en:Auth"},
            info = {"是否开启鉴权及插件类型", "en:Auth enabled and plugin type"})
    public String auth;

    @ModelField(field_type = FieldType.monitor, group = BASIC, name = {"健康状态", "en:Health"},
            info = {"就绪与存活探针结果", "en:Readiness and liveness probe"})
    public String healthStatus;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = SCALE,
            name = {"命名空间数", "en:Namespace Count"}, info = {"命名空间总数", "en:Namespace count"})
    public String namespaceCount;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = SCALE,
            name = {"服务数", "en:Service Count"}, info = {"注册服务总数（各命名空间合计）", "en:Service count"})
    public String serviceCount;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = SCALE,
            name = {"实例数", "en:Instance Count"}, info = {"注册实例总数", "en:Instance count"})
    public String instanceCount;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = SCALE,
            name = {"配置数", "en:Config Count"}, info = {"各命名空间配置条数合计", "en:Config count"})
    public String configCount;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = SCALE,
            name = {"客户端数", "en:Client Count"}, info = {"当前连接的客户端数量", "en:Connected clients"})
    public String clientCount;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = SCALE,
            name = {"订阅数", "en:Subscribe Count"}, info = {"服务订阅关系数量", "en:Subscription count"})
    public String subscribeCount;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = RUNTIME,
            name = {"CPU 使用率(%)", "en:CPU Usage(%)"}, info = {"进程 CPU 占用百分比", "en:CPU usage percent"})
    public String cpu;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = RUNTIME,
            name = {"系统负载", "en:System Load"}, info = {"系统平均负载", "en:System load average"})
    public String load;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = CLUSTER,
            name = {"节点数", "en:Node Count"}, info = {"集群成员总数", "en:Cluster member count"})
    public String clusterNodeCount;

    @ModelField(field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = CLUSTER,
            name = {"在线节点数", "en:Up Nodes"}, info = {"状态为 UP 的节点数", "en:Nodes in UP state"})
    public String clusterUpCount;

    @ModelField(field_type = FieldType.monitor, group = CLUSTER, name = {"Raft 主节点", "en:Raft Leader"},
            info = {"命名空间元数据的 Raft 主节点地址", "en:Raft leader of naming metadata"})
    public String raftLeader;

    @ModelField(field_type = FieldType.monitor, group = CLUSTER, name = {"Raft 端口", "en:Raft Port"},
            info = {"节点间 Raft 通信端口", "en:Raft port"})
    public String raftPort;

    @Override
    public Map<String, String> monitor(String id) {
        Map<String, String> stats = new LinkedHashMap<>();
        stats.put("id", "1");
        stats.put("statsTime", TIME.format(LocalDateTime.now()));
        stats.put("path", getAppContext().getDetectedPath());

        NacosApi nacosApi;
        try {
            nacosApi = getNacosApi();
        } catch (Exception e) {
            // 连接信息推导失败时仍返回采集时间与路径，避免整页 500
            return fill(stats, "serverAddr", "version", "serverMode", "auth", "healthStatus",
                    "namespaceCount", "serviceCount", "instanceCount", "configCount",
                    "clientCount", "subscribeCount", "cpu", "load",
                    "clusterNodeCount", "clusterUpCount", "raftLeader", "raftPort");
        }
        stats.put("serverAddr", nacosApi.serverAddr());

        collectServerState(nacosApi, stats);
        collectNamespaces(nacosApi, stats);
        collectMetrics(nacosApi, stats);
        collectCluster(nacosApi, stats);
        collectHealth(nacosApi, stats);
        return fill(stats, "version", "serverMode", "auth", "healthStatus",
                "namespaceCount", "serviceCount", "instanceCount", "configCount",
                "clientCount", "subscribeCount", "cpu", "load",
                "clusterNodeCount", "clusterUpCount", "raftLeader", "raftPort");
    }

    @Override
    public Map<String, String> show(String id) {
        return monitor(id);
    }

    /**
     * 服务端自述：版本、单机/集群与鉴权开关。
     */
    private void collectServerState(NacosApi nacosApi, Map<String, String> stats) {
        try {
            Map<String, Object> state = nacosApi.getServerState();
            if (state == null) return;
            putIfPresent(stats, "version", state.get("version"));
            String mode = stringOf(state, "standalone_mode");
            if (mode.isEmpty()) mode = stringOf(state, "function_mode");
            putIfPresent(stats, "serverMode", mode);
            String authEnabled = stringOf(state, "auth_enabled");
            String authSystem = stringOf(state, "auth_system_type");
            if (!authEnabled.isEmpty()) {
                stats.put("auth", "true".equalsIgnoreCase(authEnabled) ? "开启(" + authSystem + ")" : "关闭");
            }
        } catch (Exception e) {
            logError("Nacos server state query failed", e);
        }
    }

    /**
     * 命名空间数量与配置条数合计：Nacos 没有全局配置计数接口，按命名空间返回的 configCount 汇总。
     */
    private void collectNamespaces(NacosApi nacosApi, Map<String, String> stats) {
        try {
            List<Object> namespaces = nacosApi.getNamespaces();
            if (namespaces == null) return;
            int configs = 0;
            for (Object item : namespaces) {
                Map<String, Object> ns = asMap(item);
                if (ns == null) continue;
                Object count = ns.get("configCount");
                if (count instanceof Number) configs += ((Number) count).intValue();
            }
            stats.put("namespaceCount", String.valueOf(namespaces.size()));
            stats.put("configCount", String.valueOf(configs));
        } catch (Exception e) {
            logError("Nacos namespace metrics query failed", e);
        }
    }

    /**
     * 运行期指标：服务/实例/客户端规模与进程资源占用。
     */
    private void collectMetrics(NacosApi nacosApi, Map<String, String> stats) {
        try {
            Map<String, Object> metrics = nacosApi.getOperatorMetrics();
            if (metrics == null) return;
            putIfPresent(stats, "serviceCount", metrics.get("serviceCount"));
            putIfPresent(stats, "instanceCount", metrics.get("instanceCount"));
            putIfPresent(stats, "clientCount", metrics.get("clientCount"));
            putIfPresent(stats, "subscribeCount", metrics.get("subscribeCount"));
            putIfPresent(stats, "cpu", percent(metrics.get("cpu")));
            putIfPresent(stats, "load", metrics.get("load"));
        } catch (Exception e) {
            logError("Nacos operator metrics query failed", e);
        }
    }

    /**
     * 集群节点：单机模式只有一个自身节点，集群模式为全部成员，主节点取命名空间元数据的 Raft leader。
     */
    private void collectCluster(NacosApi nacosApi, Map<String, String> stats) {
        try {
            List<Object> nodes = nacosApi.getClusterNodes();
            if (nodes == null) return;
            int up = 0;
            for (Object item : nodes) {
                Map<String, Object> node = asMap(item);
                if (node == null) continue;
                if ("UP".equalsIgnoreCase(stringOf(node, "state"))) up++;
                Map<String, Object> extend = asMap(node.get("extendInfo"));
                if (extend == null) continue;
                if (!stats.containsKey("raftPort")) putIfPresent(stats, "raftPort", extend.get("raftPort"));
                if (!stats.containsKey("raftLeader")) {
                    Map<String, Object> raftMeta = asMap(extend.get("raftMetaData"));
                    Map<String, Object> metaMap = raftMeta == null ? null : asMap(raftMeta.get("metaDataMap"));
                    Map<String, Object> namingMeta = metaMap == null ? null : asMap(metaMap.get("naming_service_metadata"));
                    putIfPresent(stats, "raftLeader", namingMeta == null ? null : namingMeta.get("leader"));
                }
            }
            stats.put("clusterNodeCount", String.valueOf(nodes.size()));
            stats.put("clusterUpCount", String.valueOf(up));
        } catch (Exception e) {
            logError("Nacos cluster nodes query failed", e);
        }
    }

    private void collectHealth(NacosApi nacosApi, Map<String, String> stats) {
        try {
            String readiness = nacosApi.isHealthy(NacosConstants.HEALTH_READINESS_PATH) ? "就绪" : "未就绪";
            String liveness = nacosApi.isHealthy(NacosConstants.HEALTH_LIVENESS_PATH) ? "存活" : "失活";
            stats.put("healthStatus", readiness + " / " + liveness);
        } catch (Exception e) {
            logError("Nacos health probe failed", e);
        }
    }

    /**
     * 占比类指标按百分比展示：Nacos 返回 0~1 的小数，四舍五入到两位。
     */
    private String percent(Object value) {
        if (value instanceof Number) {
            return String.format(Locale.ROOT, "%.2f", ((Number) value).doubleValue() * 100);
        }
        String text = value == null ? "" : String.valueOf(value);
        try {
            return text.isEmpty() ? null : String.format(Locale.ROOT, "%.2f", Double.parseDouble(text) * 100);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void putIfPresent(Map<String, String> stats, String key, Object value) {
        if (value == null) return;
        String text = String.valueOf(value);
        if (text.trim().isEmpty() || "null".equalsIgnoreCase(text)) return;
        stats.put(key, text);
    }

    /**
     * 采集失败的指标统一补 "-"，前端不出现空白格。
     */
    private Map<String, String> fill(Map<String, String> stats, String... keys) {
        for (String key : keys) stats.putIfAbsent(key, "-");
        return stats;
    }
}
