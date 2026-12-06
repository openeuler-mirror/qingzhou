package qingzhou.dto.meta;

import java.util.LinkedHashSet;

public class App extends Base {
    public String roles = "";
    public String className;
    public String[] name;
    public String[] info = new String[0];
    public String icon = "";

    // 图标内容的 base64，由 AppDriver 启动时填好随注册上报，供 /icon 单独请求取用；icon 仍保留原有图标名或路径。
    // null 表示无图标：序列化按“默认实例的值”判等（JsonImpl.toNonDefaultMap），
    // 不可改回 ""，否则无图标的应用也会在注册报文里带上该字段
    public String iconBase64;
    // 引擎自动探测到的运行时路径，仅探测型应用有值；同一应用多实例据此区分各自的运行时目录
    public String detectedPath;

    // 固定顺序：qingzhou.agent.AgentInstanceManager.fingerprints 计算指纹
    public final LinkedHashSet<Model> models = new LinkedHashSet<>();
    public final LinkedHashSet<Menu> menus = new LinkedHashSet<>();
    public final LinkedHashSet<I18n> i18ns = new LinkedHashSet<>();
}
