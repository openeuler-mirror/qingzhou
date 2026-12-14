package qingzhou.app.rocketmq;

import java.util.List;
import java.util.Map;

import qingzhou.api.action.Page;
import qingzhou.api.action.Show;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;

/** 集群内的 Broker 列表：地址、版本、收发 TPS、磁盘与运行时长。 */
@Model(code = "brokers", order = 3, icon = "DataBoard",
        name = {"Broker 列表", "en:Brokers"}, info = {"RocketMQ 集群内的 Broker 节点", "en:Broker nodes in the RocketMQ cluster"})
public class Brokers extends RocketMqListModel implements Page, Show {

    @ModelField(id = true, list = true, show = true, readonly = true,
            name = {"Broker 名称", "en:Broker Name"}, info = {"Broker 节点名称", "en:Broker node name"})
    public String brokerName;
    @ModelField(list = true, show = true, readonly = true,
            name = {"集群", "en:Cluster"}, info = {"所属集群", "en:Cluster name"})
    public String cluster;
    @ModelField(list = true, show = true, readonly = true,
            name = {"Broker ID", "en:Broker ID"}, info = {"0 为主节点", "en:0 means master"})
    public String brokerId;
    @ModelField(list = true, show = true, readonly = true,
            name = {"地址", "en:Address"}, info = {"Broker 监听地址", "en:Broker listen address"})
    public String address;
    @ModelField(list = true, show = true, readonly = true,
            name = {"版本", "en:Version"}, info = {"Broker 版本", "en:Broker version"})
    public String version;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"生产 TPS", "en:In TPS"}, info = {"当前消息写入速率", "en:Current message produce rate"})
    public String inTps;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"消费 TPS", "en:Out TPS"}, info = {"当前消息消费速率", "en:Current message consume rate"})
    public String outTps;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"磁盘使用率(%)", "en:Disk Used (%)"}, info = {"存储磁盘使用率", "en:Store disk usage"})
    public String diskUsedPercent;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"运行时长(小时)", "en:Uptime (h)"}, info = {"Broker 已运行时长", "en:Broker uptime in hours"})
    public String uptimeHours;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"主从等待(ms)", "en:Process Wait (ms)"}, info = {"主从同步等待时间", "en:Master-slave sync wait"})
    public String processWaitMs;

    @Override
    protected List<Map<String, String>> loadData() {
        return admin().clusters();
    }

    @Override
    protected String idKey() {
        return "brokerName";
    }

    @Override
    public Map<String, String> show(String id) throws Exception {
        return findById(id);
    }
}
