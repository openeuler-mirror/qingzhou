package qingzhou.user;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Collectors;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Reference;
import qingzhou.crypto.Crypto;
import qingzhou.crypto.MessageDigest;
import qingzhou.logger.Logger;
import qingzhou.xml.Xml;

/**
 * 登录账号只读缓存：启动时从 conf/users.xml 一次加载全部用户，修改文件需重启生效。
 */
@Component(configurationPid = "qingzhou-http-server", configurationPolicy = ConfigurationPolicy.REQUIRE,
        service = UserService.class)
public class UserService {
    private static final String USERS_XPATH = "/users/user";
    private static final String DECOY_PASSWORD = "qingzhou-user-decoy-password";

    @Reference
    private Xml xml;
    @Reference
    private Crypto crypto;
    @Reference
    private Logger logger;

    private MessageDigest messageDigest;
    private String decoyDigest;
    private Map<String, Properties> users = Collections.emptyMap();

    @Activate
    public void init(Map<String, String> config) {
        messageDigest = crypto.getMessageDigest();
        decoyDigest = messageDigest.digest(DECOY_PASSWORD);
        users = load(new File(config.get("qingzhou.instance"), "conf/users.xml"));
    }

    private Map<String, Properties> load(File file) {
        if (!file.isFile()) return Collections.emptyMap(); // 无 users.xml 即不启用本地登录（如 Agent）
        try {
            List<Properties> nodes = xml.parse(file).getNodes(USERS_XPATH);
            Map<String, Properties> loaded = new HashMap<>();
            for (Properties node : nodes) {
                String username = normalize(node);
                if (username == null) {
                    logger.warn("ignored invalid user node in conf/users.xml");
                    continue;
                }
                if (loaded.putIfAbsent(username, node) != null) {
                    logger.warn("duplicate user '" + username + "' in " + file + ", ignored");
                }
            }
            return Collections.unmodifiableMap(loaded);
        } catch (Exception e) {
            throw new IllegalStateException("failed to load users from " + file, e);
        }
    }

    /**
     * 校验账号口令并返回启用中的账号；用户不存在时也执行一次等价慢哈希，抹平用户名枚举的时序差。
     */
    public Properties authenticate(String username, String password) {
        String plainPassword = password == null ? "" : password;
        Properties account = username == null ? null : users.get(username);
        String stored = account == null ? decoyDigest : account.getProperty("password");
        boolean matched = messageDigest.matches(plainPassword, stored);
        if (!matched || account == null || "false".equalsIgnoreCase(account.getProperty("enabled"))) return null;
        return account;
    }

    /**
     * 会话令牌的逐请求回查：账号必须仍存在、未禁用，且口令摘要指纹与令牌签发时一致。
     */
    public Properties verifySessionUser(String username, String credentialFingerprint) {
        if (credentialFingerprint == null) return null;
        Properties account = users.get(username);
        if (account == null || "false".equalsIgnoreCase(account.getProperty("enabled"))
                || !credentialFingerprint(account).equals(credentialFingerprint)) {
            return null;
        }
        return account;
    }

    public String credentialFingerprint(Properties account) {
        return account == null ? "" : credentialFingerprint(messageDigest, account);
    }

    public static String credentialFingerprint(MessageDigest messageDigest, Properties account) {
        // Base16Coder 输出大写，指纹统一小写后截取前 16 位
        return messageDigest.sha256(account.getProperty("password")).toLowerCase(Locale.ROOT).substring(0, 16);
    }

    public static String[] roles(Properties account) {
        String roles = account.getProperty("roles");
        return roles == null || roles.isEmpty() ? new String[0] : roles.split(",");
    }

    public static String normalize(Properties node) {
        String username = trimToNull(node.getProperty("name"));
        String password = trimToNull(node.getProperty("password"));
        if (username == null || username.length() > 128 || password == null) return null;

        node.setProperty("name", username);
        node.setProperty("password", password);
        String roles = node.getProperty("roles");
        node.setProperty("roles", roles == null ? "" : Arrays.stream(roles.split(","))
                .map(String::trim).filter(role -> !role.isEmpty()).distinct().collect(Collectors.joining(",")));
        node.setProperty("enabled", String.valueOf(!"false".equalsIgnoreCase(trimToNull(node.getProperty("enabled")))));
        String totpSecret = trimToNull(node.getProperty("totpSecret"));
        if (totpSecret == null) node.remove("totpSecret");
        else node.setProperty("totpSecret", totpSecret);
        return username;
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}