package qingzhou.command.cmd.init;

import java.io.File;
import java.util.List;
import java.util.Properties;

import qingzhou.command.ConsoleInput;
import qingzhou.user.UserService;
import qingzhou.xml.impl.XmlImpl;

/**
 * 初始化本地登录用户：conf/users.xml 存在且尚无有效账号时，提示创建首个账号，此后仍由人工维护。
 */
final class UserStep {
    // 用户名上限与 UserService.normalize 的运行期校验一致，再放宽也是启动时被忽略
    private static final int MAX_USERNAME_CHARS = 128;
    private static final int MIN_PASSWORD_CHARS = 8;
    private static final String USERS_XPATH = "/users/user";

    void init(Init init) throws Exception {
        File usersFile = init.confFile("users.xml");
        // 无 users.xml 即该实例不启用本地登录（如 Agent）：与 UserService.load 同源判定，不代建文件
        if (!usersFile.isFile()) return;

        List<Properties> nodes;
        try {
            XmlImpl xml = new XmlImpl();
            xml.init();
            nodes = xml.parse(usersFile).getNodes(USERS_XPATH);
        } catch (Exception e) {
            // 坏文件在运行期会让实例启动失败，init 不代为修复，提示后跳过
            init.log("Skip user initialization: conf/users.xml is not parseable (" + e.getMessage() + ").");
            return;
        }
        for (Properties node : nodes) {
            if (UserService.normalize(node) != null) return; // 已有账号则静默跳过，后续增删改由人工维护
        }

        // 默认否，与 Init 其余步骤一致；空 users.xml 时跳过则管控台无法本地登录，需要账号时输入 y
        if (!init.confirm("Initialize a login user for console access? [y/N] ")) return;

        String username = readUsername(init);
        if (username == null) return; // 终端已关闭，放弃本次初始化
        String password;
        try {
            password = readPassword(init);
        } catch (IllegalStateException e) { // readConfirmedPassword 的 EOF 中止语义在此降级为跳过
            init.log("Login user initialization aborted: " + e.getMessage());
            return;
        }

        String line = "    <user name=\"" + escape(username)
                + "\" password=\"" + escape(init.getCrypto().getMessageDigest().digest(password))
                + "\" roles=\"" + escape(readRoles()) + "\" enabled=\"true\"/>";
        String content = insertUserLine(Init.read(usersFile), line);
        if (content == null) {
            init.log("Cannot locate the users root element in conf/users.xml, login user not written.");
            return;
        }
        Init.write(usersFile, content);
        init.log("Login user '" + username + "' added to conf/users.xml.");
    }

    private String readUsername(Init init) {
        while (true) {
            String input = ConsoleInput.readLine("Login username: ");
            if (input == null) return null;
            String username = input.trim();
            // 控制字符会破坏 XML 良构性，写入即导致启动失败；长度上限与运行期校验一致
            if (!username.isEmpty() && username.length() <= MAX_USERNAME_CHARS
                    && username.chars().allMatch(c -> c >= 0x20 || c == '\t')) return username;
            init.log("Invalid username: 1-" + MAX_USERNAME_CHARS + " visible characters required.");
        }
    }

    private String readPassword(Init init) {
        while (true) {
            String password = init.readConfirmedPassword("Input login password: ");
            if (password.length() >= MIN_PASSWORD_CHARS) return password;
            init.log("Password must be at least " + MIN_PASSWORD_CHARS + " characters.");
        }
    }

    // 首个账号默认 admin：管控台写操作均要求 admin 角色，其它角色组合留给人工维护
    private static String readRoles() {
        String roles = ConsoleInput.readLine("Roles (comma separated, default admin): ");
        roles = roles == null ? "" : roles.trim(); // EOF 时同回车，按默认值处理
        return roles.isEmpty() ? "admin" : roles;
    }

    // 属性值中的 & < > " 会破坏 XML 良构性；口令摘要本身不含这些字符，统一走同一转义路径
    private static String escape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    // 插入到 </users> 之前，保留既有注释与节点；自闭合空根节点先展开；找不到插入位置返回 null
    static String insertUserLine(String content, String line) {
        int close = content.lastIndexOf("</users>");
        if (close >= 0) {
            char prev = close > 0 ? content.charAt(close - 1) : '\n';
            String lead = prev == '\n' || prev == '\r' ? "" : "\n"; // 已在行尾则不重复补换行，兼容 CRLF
            return content.substring(0, close) + lead + line + "\n" + content.substring(close);
        }
        int emptyRoot = content.indexOf("<users/>");
        if (emptyRoot >= 0) {
            return content.substring(0, emptyRoot) + "<users>\n" + line + "\n</users>"
                    + content.substring(emptyRoot + "<users/>".length());
        }
        return null;
    }
}
