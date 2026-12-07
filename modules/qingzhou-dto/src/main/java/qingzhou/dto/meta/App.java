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

    // 应用是否启用了探测，由 AppDriver 启动时按应用清单写入。只在本进程内参与状态判定，
    // transient 保证它不随注册报文和接口下发（JsonImpl 序列化时跳过）
    public transient boolean detectionEnabled;

    // 应用的状态，由后端判定后随应用列表给前端展示：探测型应用为未发现、未运行、运行中，
    // 非探测型应用随平台一起运行，固定为运行中。
    // 状态只反映结论：不对外暴露进程号等探测细节
    public String state;

    /** 未发现：没有探测到安装目录 */
    public static final String STATE_NOT_FOUND = "notFound";
    /** 运行中：探测到安装目录，且探测到对应进程；非探测型应用固定为此状态 */
    public static final String STATE_RUNNING = "running";
    /** 未运行：探测到安装目录，但没有探测到对应进程（不代表进程一定没有运行） */
    public static final String STATE_NOT_RUNNING = "notRunning";

    /**
     * 应用的状态，判定规则只在这里定义：非探测型应用固定为运行中，探测型应用按探测结果判定。
     *
     * @param app 已由 AppDriver 写入 detectionEnabled 和 detectedPath 的应用
     * @param pid  探测到的进程号，没有则为 null
     * @return 未发现、未运行、运行中三者之一
     */
    public static String detectState(App app, Long pid) {
        if (!app.detectionEnabled) return STATE_RUNNING;
        return detectState(app.detectedPath, pid);
    }

    /**
     * 探测型应用的状态，按探测结果判定。
     *
     * @param detectedPath 探测到的安装目录，没有则为 null
     * @param pid          探测到的进程号，没有则为 null
     * @return 未发现、未运行、运行中三者之一
     */
    public static String detectState(String detectedPath, Long pid) {
        if (detectedPath == null || detectedPath.isEmpty()) return STATE_NOT_FOUND;
        return pid == null ? STATE_NOT_RUNNING : STATE_RUNNING;
    }

    // 固定顺序：qingzhou.agent.AgentInstanceManager.fingerprints 计算指纹
    public final LinkedHashSet<Model> models = new LinkedHashSet<>();
    public final LinkedHashSet<Menu> menus = new LinkedHashSet<>();
    public final LinkedHashSet<I18n> i18ns = new LinkedHashSet<>();
}
