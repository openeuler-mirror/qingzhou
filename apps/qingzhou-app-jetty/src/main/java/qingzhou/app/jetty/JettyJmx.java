package qingzhou.app.jetty;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.management.MBeanServerConnection;
import javax.management.ObjectName;

/**
 * Jetty 运行期数据采集：只从目标进程的平台 MBeanServer 读取 {@code org.eclipse.jetty.*} MBean，
 * 不解析任何本地配置文件。目标未启用 {@code jetty-jmx.xml} 时无 Jetty MBean，各方法返回空。
 */
final class JettyJmx {

    static final class ConnectorConfig {
        String port = "";
        String host = "";
        String acceptors = "";
        String maxIdleTime = "";
        String statsOn = "";
        String confidentialPort = "";

        /** 监听探测目标：未绑定地址或绑定全部地址时回环访问。 */
        String probeHost() {
            return host.isEmpty() || "0.0.0.0".equals(host) || "::".equals(host) ? "127.0.0.1" : host;
        }
    }

    private JettyJmx() {
    }

    /** 版本取自 {@code org.eclipse.jetty.server:type=server} 的 version 属性；取不到返回空串。 */
    static String version(MBeanServerConnection server) throws Exception {
        for (ObjectName on : jettyBeans(server)) {
            if ("server".equals(typeOf(on))) {
                String version = attr(server, on, "version");
                if (!version.isEmpty()) return version;
            }
        }
        return "";
    }

    /** 通道列表：匹配 type 含 connector 且能读到 port 的 MBean（兼容 Jetty 8 的 nio 与 9+ 的 server 域名）。 */
    static List<ConnectorConfig> connectors(MBeanServerConnection server) throws Exception {
        List<ConnectorConfig> connectors = new ArrayList<>();
        for (ObjectName on : jettyBeans(server)) {
            if (!typeOf(on).contains("connector")) continue;
            String port = attr(server, on, "port");
            if (port.isEmpty()) continue;
            ConnectorConfig cfg = new ConnectorConfig();
            cfg.port = port;
            cfg.host = attr(server, on, "host");
            cfg.acceptors = attr(server, on, "acceptors");
            cfg.maxIdleTime = attr(server, on, "maxIdleTime");
            cfg.statsOn = attr(server, on, "statsOn");
            cfg.confidentialPort = attr(server, on, "confidentialPort");
            connectors.add(cfg);
        }
        return connectors;
    }

    /**
     * 部署应用清单：webappcontext 与 contexthandler 两类 MBean，均须声明 contextPath；
     * contexthandlercollection / defaulthandler 等无 contextPath 的内部处理器被自然过滤掉。
     */
    static List<Map<String, String>> applications(MBeanServerConnection server) throws Exception {
        List<Map<String, String>> applications = new ArrayList<>();
        for (ObjectName on : jettyBeans(server)) {
            String type = typeOf(on);
            if (!type.contains("contexthandler") && !type.contains("webappcontext")) continue;
            String contextPath = attr(server, on, "contextPath");
            if (contextPath.isEmpty()) continue;

            String war = attr(server, on, "war");
            String docBase = war.isEmpty() ? attr(server, on, "resourceBase") : war;
            Map<String, String> app = new LinkedHashMap<>();
            app.put("name", appName(contextPath));
            app.put("contextPath", contextPath);
            app.put("docBase", docBase);
            app.put("type", type.contains("webappcontext") ? "WebApp" : "Context");
            app.put("status", "运行中");
            applications.add(app);
        }
        return applications;
    }

    private static List<ObjectName> jettyBeans(MBeanServerConnection server) throws Exception {
        Set<ObjectName> all = server.queryNames(null, null);
        List<ObjectName> result = new ArrayList<>();
        for (ObjectName on : all) {
            if (on.getDomain().startsWith("org.eclipse.jetty")) result.add(on);
        }
        return result;
    }

    private static String typeOf(ObjectName on) {
        String type = on.getKeyProperty("type");
        return type == null ? "" : type.toLowerCase(Locale.ROOT);
    }

    private static String attr(MBeanServerConnection server, ObjectName on, String name) {
        try {
            Object value = server.getAttribute(on, name);
            return value == null ? "" : String.valueOf(value);
        } catch (Exception e) {
            // 不同 Jetty 版本暴露属性集合不同，缺失属性按空值展示
            return "";
        }
    }

    /** "/demo" -> "demo"，"/" -> ROOT。 */
    private static String appName(String contextPath) {
        if (contextPath.isEmpty() || "/".equals(contextPath)) return "ROOT";
        String name = contextPath.startsWith("/") ? contextPath.substring(1) : contextPath;
        return name.isEmpty() ? "ROOT" : name;
    }
}
