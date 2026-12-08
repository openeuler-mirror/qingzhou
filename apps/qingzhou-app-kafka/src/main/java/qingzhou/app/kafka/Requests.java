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

@Model(code = "requests", order = 5, icon = "Exchange",
        name = {"请求指标", "en:Requests"}, info = {"按请求类型汇总的吞吐与耗时", "en:Throughput and latency grouped by request type"})
public class Requests extends KafkaListModel implements Page, Show {

    @ModelField(id = true, list = true, show = true, readonly = true, search = true,
            name = {"请求类型", "en:Request"}, info = {"Kafka 协议请求类型，如 Produce、FetchConsumer", "en:Kafka protocol request type, e.g. Produce or FetchConsumer"})
    public String request;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"累计请求数", "en:Requests"}, info = {"Broker 启动以来该请求类型的累计请求数", "en:Requests since broker start"})
    public String requestTotal;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"累计错误数", "en:Errors"}, info = {"Broker 启动以来该请求类型的累计错误数", "en:Errors since broker start"})
    public String requestErrors;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"平均耗时(ms)", "en:Avg Time (ms)"}, info = {"该请求类型的平均端到端处理耗时", "en:Average end-to-end processing time"})
    public String avgLatencyMs;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"P99耗时(ms)", "en:P99 Time (ms)"}, info = {"该请求类型的 P99 处理耗时", "en:P99 processing time"})
    public String p99LatencyMs;
    @ModelField(list = true, show = true, readonly = true, numeric = true,
            name = {"最大耗时(ms)", "en:Max Time (ms)"}, info = {"该请求类型的历史最大处理耗时", "en:Maximum processing time"})
    public String maxLatencyMs;

    @ModelField(name = {"统计时间", "en:Stats Time"}, info = {"监控数据采集时间", "en:Statistics generation time"}, field_type = FieldType.monitor, group = "Basic")
    public String statsTime;
    @ModelField(name = {"请求速率(次/秒)", "en:Requests (/s)"}, info = {"该请求类型最近一分钟的请求速率", "en:Requests per second in the last minute"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Traffic")
    public String requestRate;
    @ModelField(name = {"错误速率(次/秒)", "en:Errors (/s)"}, info = {"该请求类型最近一分钟的错误速率", "en:Errors per second in the last minute"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Error")
    public String errorRate;
    @ModelField(name = {"累计请求数", "en:Requests"}, info = {"Broker 启动以来该请求类型的累计请求数", "en:Requests since broker start"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Traffic")
    public String totalRequests;
    @ModelField(name = {"平均耗时(ms)", "en:Avg Time (ms)"}, info = {"该请求类型的平均端到端处理耗时", "en:Average processing time"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Latency")
    public String avgMs;
    @ModelField(name = {"P99耗时(ms)", "en:P99 Time (ms)"}, info = {"该请求类型的 P99 处理耗时", "en:P99 processing time"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.line, group = "Latency")
    public String p99Ms;
    @ModelField(name = {"最大耗时(ms)", "en:Max Time (ms)"}, info = {"该请求类型的历史最大处理耗时", "en:Maximum processing time"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Latency")
    public String maxMs;

    @Override
    protected List<Map<String, String>> loadData() throws Exception {
        return read(KafkaJmx::requests);
    }

    @Override
    protected String idKey() {
        return "request";
    }

    @Override
    public Map<String, String> show(String id) throws Exception {
        return findById(id);
    }

    @ModelAction(code = "monitor", icon = "TrendCharts", list = true,
            name = {"监视", "en:Monitor"}, info = {"查看该请求类型的实时指标。", "en:View realtime metrics of this request type."})
    public void monitor(Request request) throws Exception {
        request.getResponse().data(read(jmx -> jmx.requestStats(monitorId(request))));
    }
}
