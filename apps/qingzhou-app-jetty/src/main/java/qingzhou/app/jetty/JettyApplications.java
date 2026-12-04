package qingzhou.app.jetty;

import java.util.List;
import java.util.Map;

import qingzhou.api.action.Page;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;

@Model(code = "applications", order = 4, icon = "ShoppingBag",
        name = {"应用管理", "en:Applications"}, info = {"展示 Jetty JMX 暴露的部署应用", "en:Applications exposed by Jetty JMX"})
public class JettyApplications extends JettyListModel implements Page {
    @ModelField(id = true, list = true, add = false, update = false, show = true, readonly = true, name = {"应用名称", "en:App Name"}, info = {"应用名称，如 demo", "en:App name, e.g. demo"})
    public String name;
    @ModelField(name = {"上下文路径", "en:Context Path"}, info = {"应用访问路径，如 /demo", "en:Application access path, e.g. /demo"}, list = true, show = true, required = true)
    public String contextPath;
    @ModelField(name = {"部署位置", "en:DocBase"}, info = {"应用 war 包或资源目录", "en:Application war or resource directory"}, list = true, show = true, required = true)
    public String docBase;
    @ModelField(name = {"部署方式", "en:Type"}, info = {"WebApp 或 Context 处理器", "en:WebApp or Context handler"}, list = true, show = true, readonly = true)
    public String type;
    @ModelField(name = {"运行状态", "en:Status"}, info = {"Jetty 进程运行状态", "en:Jetty process status"}, list = true, show = true, readonly = true)
    public String status;

    @Override
    protected List<Map<String, String>> loadData() throws Exception {
        String home = getJettyBaseDir();
        return JettyProcess.read(home, (server, pid) -> JettyJmx.applications(server));
    }

    @Override
    protected String idKey() {
        return "name";
    }
}
