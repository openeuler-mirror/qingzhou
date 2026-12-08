package qingzhou.app.rocketmq;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import qingzhou.api.ChartType;
import qingzhou.api.FieldType;
import qingzhou.api.action.Monitor;
import qingzhou.api.action.Show;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;

/** 首页：集群、Broker 与 Topic 概览；Broker 未启动时展示离线状态。 */
@Model(code = "dashboard", order = 0, icon = "HomeFilled",
        name = {"首页", "en:Dashboard"}, info = {"RocketMQ 集群运行概览", "en:RocketMQ cluster runtime overview"})
public class Dashboard extends RocketMqModelBase implements Show, Monitor {

    @ModelField(id = true, show = false, name = {"编号", "en:ID"}, field_type = FieldType.monitor)
    public String id;
    @ModelField(name = {"运行状态", "en:Status"}, info = {"Broker 是否可访问", "en:Whether the broker is reachable"}, field_type = FieldType.monitor, group = "Basic")
    public String running;
    @ModelField(name = {"统计时间", "en:Stats Time"}, info = {"监控数据采集时间", "en:Statistics generation time"}, field_type = FieldType.monitor, group = "Basic")
    public String statsTime;
    @ModelField(name = {"安装路径", "en:Install Path"}, info = {"RocketMQ 安装路径", "en:RocketMQ installation path"}, field_type = FieldType.monitor, group = "Basic")
    public String path;
    @ModelField(name = {"NameServer", "en:NameServer"}, info = {"管理命令使用的 NameServer 地址", "en:NameServer address used by admin commands"}, field_type = FieldType.monitor, group = "Cluster")
    public String namesrv;
    @ModelField(name = {"集群名称", "en:Cluster"}, info = {"Broker 所属集群", "en:Cluster name"}, field_type = FieldType.monitor, group = "Cluster")
    public String clusterName;
    @ModelField(name = {"Broker 数", "en:Brokers"}, info = {"集群内 Broker 数量", "en:Broker count in the cluster"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Cluster")
    public String brokerCount;
    @ModelField(name = {"版本", "en:Version"}, info = {"Broker 版本", "en:Broker version"}, field_type = FieldType.monitor, group = "Cluster")
    public String version;
    @ModelField(name = {"主题数", "en:Topics"}, info = {"业务主题数量（不含系统主题）", "en:Business topics, excluding system topics"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Cluster")
    public String topicCount;
    @ModelField(name = {"消费组数", "en:Consumer Groups"}, info = {"已注册的业务消费组数量", "en:Registered business consumer groups"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Cluster")
    public String consumerGroups;
    @ModelField(name = {"生产 TPS", "en:In TPS"}, info = {"集群当前消息写入速率", "en:Current message produce rate of the cluster"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Traffic")
    public String inTps;
    @ModelField(name = {"消费 TPS", "en:Out TPS"}, info = {"集群当前消息消费速率", "en:Current message consume rate of the cluster"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Traffic")
    public String outTps;
    @ModelField(name = {"磁盘使用率(%)", "en:Disk Used (%)"}, info = {"Broker 存储所在磁盘使用率", "en:Disk usage of the broker store volume"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.gauge, group = "Storage")
    public String diskUsedPercent;

    @Override
    public Map<String, String> show(String id) {
        Map<String, String> stats = new LinkedHashMap<>();
        stats.put("path", getRocketMqBaseDir());
        stats.put("statsTime", DateKit.now());
        try {
            RocketMqAdmin admin = admin();
            List<Map<String, String>> brokers = admin.clusters();
            stats.put("running", "运行");
            stats.put("namesrv", admin.namesrv());
            if (!brokers.isEmpty()) {
                Map<String, String> first = brokers.get(0);
                stats.put("clusterName", first.get("cluster"));
                stats.put("brokerCount", String.valueOf(brokers.size()));
                stats.put("version", first.get("version"));
                stats.put("inTps", first.get("inTps"));
                stats.put("outTps", first.get("outTps"));
                stats.put("diskUsedPercent", first.get("diskUsedPercent"));
            }
            stats.put("topicCount", String.valueOf(admin.topics().size()));
            stats.put("consumerGroups", String.valueOf(admin.consumerGroupCount()));
            return stats;
        } catch (Exception e) {
            stats.put("running", "未启动");
            return stats;
        }
    }

    @Override
    public Map<String, String> monitor(String id) {
        return show(id);
    }
}
