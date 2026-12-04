package qingzhou.app.jetty;

import java.util.ArrayList;
import java.util.LinkedHashMap;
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

@Model(code = "connector", order = 3, icon = "Fries",
        name = {"Connector通道", "en:Connector"}, info = {"基于 Jetty JMX 的通道列表与端口/连接监控", "en:Connectors from Jetty JMX with port and connection monitoring"})
public class JettyConnector extends JettyListModel implements Page, Show {
    @ModelField(id = true, list = true, show = true, readonly = true, name = {"Connector ID", "en:Connector ID"})
    public String id;
    @ModelField(name = {"端口", "en:Port"}, info = {"Connector监听的端口", "en:Port number for Connector"}, list = true, required = true, search = true, port = true, update = false, show = true)
    public String port;
    @ModelField(name = {"地址", "en:Address"}, info = {"Connector绑定的地址", "en:Address bound by Connector"}, list = true, search = true, host = true, show = true)
    public String host;
    @ModelField(name = {"接受线程", "en:Acceptors"}, info = {"负责接受连接的分发线程数", "en:Number of acceptor threads"}, list = true, numeric = true, show = true)
    public String acceptors;
    @ModelField(name = {"空闲超时(ms)", "en:Max Idle (ms)"}, info = {"连接最大空闲时间", "en:Maximum idle time in milliseconds"}, show = true, numeric = true)
    public String maxIdleTime;
    @ModelField(name = {"统计开关", "en:Stats On"}, info = {"是否开启 Connector 统计", "en:Whether connector statistics are enabled"}, list = true, show = true, readonly = true, input_type = qingzhou.api.InputType.select, options = {"true", "false"})
    public String statsOn;
    @ModelField(name = {"SSL端口", "en:Confidential Port"}, info = {"SSL 重定向端口", "en:SSL confidential port"}, show = true, port = true)
    public String confidentialPort;
    @ModelField(name = {"统计时间", "en:Stats Time"}, info = {"监控数据采集时间", "en:Statistics generation time"}, field_type = FieldType.monitor, group = "Basic")
    public String statsTime;
    @ModelField(name = {"监听状态", "en:Listening"}, info = {"端口是否处于监听状态", "en:Whether the port is listening"}, field_type = FieldType.monitor, group = "Connection")
    public String listening;
    @ModelField(name = {"当前连接数", "en:Connections"}, info = {"该端口当前已建立的连接数（本机 lsof 统计）", "en:Established connections on this port"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Connection")
    public String currentConnections;

    @Override
    protected List<Map<String, String>> loadData() throws Exception {
        String home = getJettyBaseDir();
        List<Map<String, String>> rows = new ArrayList<>();
        for (JettyJmx.ConnectorConfig connector : JettyProcess.read(home, (server, pid) -> JettyJmx.connectors(server))) {
            Map<String, String> row = new LinkedHashMap<>();
            row.put("id", connector.port);
            row.put("port", connector.port);
            row.put("host", connector.host);
            row.put("acceptors", connector.acceptors);
            row.put("maxIdleTime", connector.maxIdleTime);
            row.put("statsOn", connector.statsOn);
            row.put("confidentialPort", connector.confidentialPort);
            rows.add(row);
        }
        return rows;
    }

    @Override
    protected String idKey() {
        return "id";
    }

    @Override
    public Map<String, String> show(String id) throws Exception {
        Map<String, String> found = findById(id);
        return found != null ? found : new LinkedHashMap<>();
    }

    // 覆盖框架默认 monitor 动作：默认动作未声明 list，列表行不会生成"监视"按钮
    @ModelAction(code = "monitor", icon = "TrendCharts", list = true,
            name = {"监视", "en:Monitor"}, info = {"查看该通道的端口监听与连接指标。", "en:View listening and connection metrics of this connector."})
    public void monitor(Request request) throws Exception {
        String port = monitorId(request);
        String home = getJettyBaseDir();
        Map<String, String> stats = JettyProcess.read(home, (server, pid) -> {
            for (JettyJmx.ConnectorConfig connector : JettyJmx.connectors(server)) {
                if (port.equals(connector.port)) {
                    return JettyMetrics.connectorStats(connector);
                }
            }
            return null;
        });
        if (stats == null) {
            throw new IllegalStateException("未找到 Jetty Connector: " + port);
        }
        request.getResponse().data(stats);
    }
}
