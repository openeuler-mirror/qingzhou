package qingzhou.app.kafka;

import java.util.List;
import java.util.Map;

import qingzhou.api.ChartType;
import qingzhou.api.FieldType;
import qingzhou.api.Request;
import qingzhou.api.action.Page;
import qingzhou.api.action.Show;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelAction;
import qingzhou.api.annotations.ModelField;

@Model(code = "topics", order = 3, icon = "Collection",
        name = {"主题管理", "en:Topics"}, info = {"本 Broker 承载的主题及其流量与磁盘占用", "en:Topics hosted by this broker with traffic and disk usage"})
public class Topics extends KafkaListModel implements Page, Show {

    @ModelField(id = true, list = true, show = true, readonly = true, search = true,
            name = {"主题名称", "en:Topic Name"}, info = {"主题名称", "en:Topic name"})
    public String name;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"分区数", "en:Partitions"}, info = {"本 Broker 上的分区数量", "en:Partitions hosted by this broker"})
    public String partitionCount;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"磁盘占用(MB)", "en:Size (MB)"}, info = {"主题在本 Broker 上的日志文件总大小", "en:Log size of the topic on this broker"})
    public String sizeMb;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"累计消息数", "en:Messages"}, info = {"Broker 启动以来该主题写入的消息总数", "en:Messages written since broker start"})
    public String messagesTotal;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"消息入速率(条/秒)", "en:Messages In (/s)"}, info = {"该主题最近一分钟的消息写入速率", "en:Messages written per second in the last minute"})
    public String messagesInPerSec;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"入流量(MB/秒)", "en:Bytes In (MB/s)"}, info = {"该主题最近一分钟的字节写入速率", "en:Bytes written per second in the last minute"})
    public String bytesInPerSec;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"出流量(MB/秒)", "en:Bytes Out (MB/s)"}, info = {"该主题最近一分钟的字节读取速率", "en:Bytes read per second in the last minute"})
    public String bytesOutPerSec;

    @ModelField(name = {"统计时间", "en:Stats Time"}, info = {"监控数据采集时间", "en:Statistics generation time"}, field_type = FieldType.monitor, group = "Basic")
    public String statsTime;
    @ModelField(name = {"消息入速率(条/秒)", "en:Messages In (/s)"}, info = {"该主题最近一分钟的消息写入速率", "en:Messages written per second in the last minute"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Message")
    public String msgRate;
    @ModelField(name = {"累计消息数", "en:Messages"}, info = {"Broker 启动以来该主题写入的消息总数", "en:Messages written since broker start"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Message")
    public String msgTotal;
    @ModelField(name = {"入流量(MB/秒)", "en:Bytes In (MB/s)"}, info = {"该主题最近一分钟的字节写入速率", "en:Bytes written per second in the last minute"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Traffic")
    public String bytesInRate;
    @ModelField(name = {"出流量(MB/秒)", "en:Bytes Out (MB/s)"}, info = {"该主题最近一分钟的字节读取速率", "en:Bytes read per second in the last minute"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Traffic")
    public String bytesOutRate;
    @ModelField(name = {"累计入流量(MB)", "en:Bytes In Total (MB)"}, info = {"Broker 启动以来该主题写入的字节总数", "en:Bytes written since broker start"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Traffic")
    public String bytesInTotal;
    @ModelField(name = {"累计出流量(MB)", "en:Bytes Out Total (MB)"}, info = {"Broker 启动以来该主题读取的字节总数", "en:Bytes read since broker start"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Traffic")
    public String bytesOutTotal;
    @ModelField(name = {"分区数", "en:Partitions"}, info = {"本 Broker 上的分区数量", "en:Partitions hosted by this broker"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Disk")
    public String partitions;
    @ModelField(name = {"磁盘占用(MB)", "en:Size (MB)"}, info = {"主题在本 Broker 上的日志文件总大小", "en:Log size of the topic on this broker"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.bar, group = "Disk")
    public String hostedSizeMb;

    @Override
    protected List<Map<String, String>> loadData() throws Exception {
        return read(KafkaJmx::topics);
    }

    @Override
    protected String idKey() {
        return "name";
    }

    @Override
    public Map<String, String> show(String id) throws Exception {
        return findById(id);
    }

    @ModelAction(code = "monitor", icon = "TrendCharts", list = true,
            name = {"监视", "en:Monitor"}, info = {"查看该主题的实时运行指标。", "en:View realtime metrics of this topic."})
    public void monitor(Request request) throws Exception {
        request.getResponse().data(read(jmx -> jmx.topicStats(monitorId(request))));
    }
}
