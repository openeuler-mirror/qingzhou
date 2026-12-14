package qingzhou.app.nacos;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Properties;

/**
 * 探测目录下的连接信息：端口与鉴权全部取自 conf/application.properties，
 * 缺省项按 Nacos 自身的默认值补齐，因此应用无需任何人工配置。
 * <p>
 * 每个探测到的安装目录对应一个应用实例，连接信息随实例走，同机多个 Nacos 互不串用。
 * <p>
 * 2.x 与 3.x 的鉴权方式不同：2.x 的 accessToken 只校验签名，可用配置里的密钥本地签发；
 * 3.x 管理接口按用户身份做权限校验，自签 token 会被判 403，需要用控制台访问服务端时使用的
 * server identity（nacos.core.auth.server.identity.key/value）作为请求头，仍取自同一份配置。
 */
public final class NacosInstall {
    private static final String CONFIG_PATH = "conf/application.properties";
    // 2.x 主端口为 server.port，3.x 起改名 nacos.server.main.port
    private static final String PORT_2X_KEY = "server.port";
    private static final String PORT_3X_KEY = "nacos.server.main.port";
    private static final String DEFAULT_PORT = "8848";
    private static final String AUTH_ENABLED_KEY = "nacos.core.auth.enabled";
    private static final String ADMIN_AUTH_ENABLED_KEY = "nacos.core.auth.admin.enabled";
    private static final String AUTH_SYSTEM_KEY = "nacos.core.auth.system.type";
    private static final String DEFAULT_AUTH_SYSTEM = "nacos";
    private static final String TOKEN_SECRET_KEY = "nacos.core.auth.plugin.nacos.token.secret.key";
    private static final String IDENTITY_KEY = "nacos.core.auth.server.identity.key";
    private static final String IDENTITY_VALUE = "nacos.core.auth.server.identity.value";
    // 未配置密钥时 Nacos 内置鉴权插件使用的固定值
    private static final String DEFAULT_TOKEN_SECRET_KEY =
            "SecretKey012345678901234567890123456789012345678901234567890123456789";

    private final String serverAddr;
    private final String accessToken;
    private final String identityKey;
    private final String identityValue;

    private NacosInstall(String serverAddr, String accessToken, String identityKey, String identityValue) {
        this.serverAddr = serverAddr;
        this.accessToken = accessToken;
        this.identityKey = identityKey;
        this.identityValue = identityValue;
    }

    public static NacosInstall of(String home) {
        Properties config = load(home);
        String port = value(config, PORT_2X_KEY, value(config, PORT_3X_KEY, DEFAULT_PORT));
        // 应用与被管实例同机部署，且目标可能绑定通配地址，取回环地址访问
        String serverAddr = "http://127.0.0.1:" + port;

        String identityKey = value(config, IDENTITY_KEY, "");
        String identityValue = value(config, IDENTITY_VALUE, "");
        if (identityKey.isEmpty() || identityValue.isEmpty()) {
            identityKey = null;
            identityValue = null;
        }

        boolean authEnabled = Boolean.parseBoolean(value(config, AUTH_ENABLED_KEY, "false"));
        // 3.x 的管理接口鉴权独立于客户端鉴权，默认开启
        boolean adminAuthEnabled = Boolean.parseBoolean(value(config, ADMIN_AUTH_ENABLED_KEY, "false"));
        if (!authEnabled && !adminAuthEnabled) {
            return new NacosInstall(serverAddr, null, identityKey, identityValue);
        }

        String authSystem = value(config, AUTH_SYSTEM_KEY, DEFAULT_AUTH_SYSTEM);
        if (!DEFAULT_AUTH_SYSTEM.equals(authSystem)) {
            throw new IllegalStateException("不支持的 Nacos 鉴权插件: " + authSystem + "，当前仅支持 " + DEFAULT_AUTH_SYSTEM);
        }
        String secretKey = value(config, TOKEN_SECRET_KEY, DEFAULT_TOKEN_SECRET_KEY);
        return new NacosInstall(serverAddr, NacosJwt.issue(secretKey), identityKey, identityValue);
    }

    public String serverAddr() {
        return serverAddr;
    }

    /**
     * 未开启鉴权时为 {@code null}，请求不带 accessToken。
     */
    public String accessToken() {
        return accessToken;
    }

    /**
     * 3.x 的服务端身份请求头；2.x 或未配置时为 {@code null}。
     */
    public String identityKey() {
        return identityKey;
    }

    public String identityValue() {
        return identityValue;
    }

    private static Properties load(String home) {
        Properties config = new Properties();
        try (InputStream in = Files.newInputStream(Paths.get(home, CONFIG_PATH))) {
            config.load(in);
        } catch (IOException e) {
            throw new IllegalStateException("读取 Nacos 配置失败: " + home + "/" + CONFIG_PATH, e);
        }
        return config;
    }

    private static String value(Properties config, String key, String defaultValue) {
        String value = config.getProperty(key);
        return value == null || value.trim().isEmpty() ? defaultValue : value.trim();
    }
}
