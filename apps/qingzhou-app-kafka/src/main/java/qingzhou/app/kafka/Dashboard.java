package qingzhou.app.kafka;

import java.util.LinkedHashMap;
import java.util.Map;

import qingzhou.api.ChartType;
import qingzhou.api.FieldType;
import qingzhou.api.action.Monitor;
import qingzhou.api.action.Show;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;

/** 首页：Broker 运行状态与集群健康概览，未启动时展示离线状态。 */
@Model(code = "dashboard", order = 0, icon = "HomeFilled",
        name = {"首页", "en:Dashboard"}, info = {"Kafka Broker 运行监控", "en:Kafka broker runtime monitoring"})
public class Dashboard extends KafkaModelBase implements Show, Monitor {

    @ModelField(id = true, show = false, name = {"编号", "en:ID"}, field_type = FieldType.monitor)
    public String id;
    @ModelField(name = {"运行状态", "en:Status"}, info = {"Kafka Broker 运行状态", "en:Kafka broker running status"}, field_type = FieldType.monitor, group = "Basic")
    public String running;
    @ModelField(name = {"统计时间", "en:Stats Time"}, info = {"监控数据采集时间", "en:Statistics generation time"}, field_type = FieldType.monitor, group = "Basic")
    public String statsTime;
    @ModelField(name = {"安装路径", "en:Install Path"}, info = {"Kafka 安装路径", "en:Kafka installation path"}, field_type = FieldType.monitor, group = "Basic")
    public String path;
    @ModelField(name = {"Kafka 版本", "en:Kafka Version"}, info = {"Broker 进程的 Kafka 版本", "en:Kafka version of the broker"}, field_type = FieldType.monitor, group = "Basic")
    public String version;
    @ModelField(name = {"Broker ID", "en:Broker ID"}, info = {"当前 Broker 的节点编号", "en:Broker node id"}, field_type = FieldType.monitor, group = "Basic")
    public String brokerId;
    @ModelField(name = {"集群 ID", "en:Cluster ID"}, info = {"Kafka 集群唯一标识", "en:Kafka cluster id"}, field_type = FieldType.monitor, group = "Basic")
    public String clusterId;
    @ModelField(name = {"Broker 状态", "en:Broker State"}, info = {"Broker 生命周期状态", "en:Broker lifecycle state"}, field_type = FieldType.monitor, group = "Basic")
    public String brokerState;
    @ModelField(name = {"主题数", "en:Topics"}, info = {"本 Broker 承载的主题数量（不含内部主题）", "en:Topics hosted by this broker, excluding internal topics"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Basic")
    public String topicCount;
    @ModelField(name = {"分区数", "en:Partitions"}, info = {"本 Broker 承载的分区数量", "en:Partitions hosted by this broker"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Basic")
    public String partitionCount;
    @ModelField(name = {"副本不足分区", "en:Under Replicated"}, info = {"ISR 小于副本数的分区数量", "en:Partitions whose ISR is smaller than replication factor"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.gauge, group = "Basic")
    public String underReplicatedPartitions;
    @ModelField(name = {"离线分区", "en:Offline Partitions"}, info = {"无可用 Leader 的分区数量", "en:Partitions without a leader"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.gauge, group = "Basic")
    public String offlinePartitionsCount;
    @ModelField(name = {"活跃控制器", "en:Active Controller"}, info = {"本节点是否为活跃 Controller（1 为是）", "en:Whether this node is the active controller"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Basic")
    public String activeControllerCount;
    @ModelField(name = {"消息入速率(条/秒)", "en:Messages In (/s)"}, info = {"全 Broker 每秒写入的消息数", "en:Messages written per second across the broker"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Traffic")
    public String messagesInPerSec;

    @Override
    public Map<String, String> show(String id) {
        try {
            Map<String, String> stats = read(KafkaJmx::stats);
            stats.put("path", getKafkaBaseDir());
            stats.put("running", "运行");
            return stats;
        } catch (KafkaNotRunningException e) {
            Map<String, String> offline = new LinkedHashMap<>();
            offline.put("path", getKafkaBaseDir());
            offline.put("running", "未启动");
            return offline;
        } catch (Exception e) {
            throw new IllegalStateException("failed to read Kafka metrics via JMX", e);
        }
    }

    @Override
    public Map<String, String> monitor(String id) {
        return show(id);
    }
}
