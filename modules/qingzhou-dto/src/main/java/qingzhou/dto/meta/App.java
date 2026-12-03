package qingzhou.dto.meta;

import java.util.LinkedHashSet;

public class App extends Base {
    public String roles = "";
    public String className;
    public String[] name;
    public String[] info = new String[0];
    public String icon = "";
    // 引擎自动探测到的安装路径，仅探测型应用（Tomcat/TongWeb 等）有值；同一应用多实例据此区分各自的安装目录
    public String detectedPath;

    // 固定顺序：qingzhou.agent.Heartbeat.fingerprints 计算指纹
    public final LinkedHashSet<Model> models = new LinkedHashSet<>();
    public final LinkedHashSet<Menu> menus = new LinkedHashSet<>();
    public final LinkedHashSet<I18n> i18ns = new LinkedHashSet<>();
}
