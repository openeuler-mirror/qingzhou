package qingzhou.app.jetty;

import java.util.LinkedHashMap;
import java.util.Map;

import qingzhou.api.ChartType;
import qingzhou.api.FieldType;
import qingzhou.api.action.Monitor;
import qingzhou.api.action.Show;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;

/** 首页：运行状态与基础信息概览；Jetty 特有数据（版本/通道/应用）取自目标 JMX，未启用时留空。 */
@Model(code = "dashboard", order = 0, icon = "HomeFilled",
        name = {"首页", "en:Dashboard"}, info = {"Jetty 运行监控", "en:Jetty runtime monitoring"})
public class Dashboard extends JettyModelBase implements Show, Monitor {

    @ModelField(id = true, show = false, name = {"编号", "en:ID"}, field_type = FieldType.monitor)
    public String id;
    @ModelField(name = {"运行状态", "en:Status"}, info = {"Jetty 进程运行状态", "en:Jetty process running status"}, field_type = FieldType.monitor, group = "Basic")
    public String running;
    @ModelField(name = {"统计时间", "en:Stats Time"}, info = {"监控数据采集时间", "en:Statistics generation time"}, field_type = FieldType.monitor, group = "Basic")
    public String statsTime;
    @ModelField(name = {"安装路径", "en:Install Path"}, info = {"Jetty 安装路径", "en:Jetty installation path"}, field_type = FieldType.monitor, group = "Basic")
    public String path;
    @ModelField(name = {"服务器版本", "en:Server Info"}, info = {"取自 Jetty Server MBean 的版本", "en:Jetty version from the Server MBean"}, field_type = FieldType.monitor, group = "Basic")
    public String serverInfo;
    @ModelField(name = {"通道数", "en:Connectors"}, info = {"Jetty JMX 暴露的 Connector 数量", "en:Connectors exposed by Jetty JMX"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Basic")
    public String connectorCount;
    @ModelField(name = {"应用数", "en:Applications"}, info = {"Jetty JMX 暴露的部署应用数量", "en:Deployed applications exposed by Jetty JMX"}, field_type = FieldType.monitor, numeric = true, chart_type = ChartType.stat, group = "Basic")
    public String applicationCount;

    @Override
    public Map<String, String> show(String id) {
        String home = getJettyBaseDir();
        Map<String, String> stats = new LinkedHashMap<>();
        stats.put("statsTime", DateKit.now());
        stats.put("path", home);
        stats.put("running", "未启动");
        try {
            stats.putAll(JettyProcess.read(home, (server, pid) -> {
                Map<String, String> values = new LinkedHashMap<>();
                values.put("running", "运行");
                values.put("serverInfo", JettyJmx.version(server));
                values.put("connectorCount", String.valueOf(JettyJmx.connectors(server).size()));
                values.put("applicationCount", String.valueOf(JettyJmx.applications(server).size()));
                return values;
            }));
        } catch (JettyNotRunningException e) {
            // 未启动时保留基础字段，Jetty 特有字段留空
        } catch (Exception e) {
            throw new IllegalStateException("failed to attach to Jetty process", e);
        }
        return stats;
    }

    @Override
    public Map<String, String> monitor(String id) {
        return show(id);
    }
}
