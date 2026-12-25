package qingzhou.dto.meta;

import java.util.LinkedHashSet;

public class App extends Base {
    public String roles = "";
    public String className;
    public String[] name;
    public String[] info = new String[0];
    public String icon = "";
    // 应用标签，逗号分隔的原文。初值须与 @App.labels 的默认值一致（见 MetaDefaultsTest）；拆分在输出给页面时进行
    public String labels = "";

    // 图标内容的 base64，null 表示无图标：序列化按“默认实例的值”判等（JsonImpl.toNonDefaultMap），不可改回 ""，否则无图标的应用也会在注册报文里带上该字段
    public String iconBase64;

    // 应用是否启用了探测，由 AppDriver 启动时按应用清单写入
    public boolean detectionEnabled;
    public String detectedPath;
    public Long detectedPid;

    // 固定顺序：qingzhou.agent.AgentInstanceManager.fingerprintOf 计算指纹
    public final LinkedHashSet<Model> models = new LinkedHashSet<>();
    public final LinkedHashSet<Menu> menus = new LinkedHashSet<>();
    public final LinkedHashSet<I18n> i18ns = new LinkedHashSet<>();
}
