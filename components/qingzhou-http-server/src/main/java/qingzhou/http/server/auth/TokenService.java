package qingzhou.http.server.auth;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import org.osgi.service.component.annotations.*;
import qingzhou.common.Configs;
import qingzhou.crypto.Cipher;
import qingzhou.crypto.Crypto;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.store.StoreFactory;
import qingzhou.user.UserService;

@Component(configurationPid = "qingzhou-http-server", configurationPolicy = ConfigurationPolicy.REQUIRE,
        service = TokenService.class)
public class TokenService {
    private static final String TOKEN_COOKIE_NAME = "auth_token";
    private static final String BEARER_PREFIX = "Bearer ";

    private static final String USER = "u";
    private static final String ROLES = "r";
    private static final String SOURCE = "s";
    private static final String FINGERPRINT = "v";
    private static final String EXPIRE = "e";

    public static final String SOURCE_LOCAL = "local";
    public static final String SOURCE_EXTERNAL = "external";

    @Reference
    private Crypto crypto;
    @Reference
    private Json json;
    @Reference
    private Logger logger;
    @Reference
    private StoreFactory storeFactory;
    @Reference
    private UserService userService;

    private long tokenExpireMillis;
    private Cipher tokenCipher;
    private String cookieSecure;
    private String cookieSamesite;
    private OnlineSessions onlineSessions;

    // 登出后吊销的 Bearer 令牌（内存态，随实例重启清空）；值为其最迟失效时刻，
    // 过期即从表中移除，防止集合无界增长。令牌本身短时效，重启不影响安全。
    private final Map<String, Long> revokedTokens = new ConcurrentHashMap<>();

    // 吊销表按需惰性清理：无新登出时过期条目不得自动回收，条目数须可观测；指标出口在 impl 包
    public int revokedTokenCount() {
        return revokedTokens.size();
    }

    @Activate
    public void init(Map<String, String> config) {
        Configs configs = new Configs(config);
        tokenExpireMillis = configs.getOrDefault("auth_token_expire_seconds", 30 * 60) * 1000L;
        cookieSecure = configs.enumValue("auth_cookie_secure", new String[]{"true", "false", "auto"}, "auto");
        // 跨站分离部署须配置 None（浏览器强制要求配合 Secure，即 HTTPS）
        cookieSamesite = configs.enumValue("auth_cookie_samesite", new String[]{"Lax", "Strict", "None"}, "Strict");

        tokenCipher = crypto.getGlobalCipher();

        // 在线会话与令牌同生共死：存活期取令牌有效期，令牌过期即视为离线
        onlineSessions = new OnlineSessions(storeFactory.getCache(OnlineSessions.CACHE_NAME), json, logger, tokenExpireMillis);
    }

    public void sendToken(String user, String[] roles, String source, String credentialFingerprint,
                          HttpRequest request, HttpResponse response) {
        String token = createToken(user, roles, source, credentialFingerprint);

        // Path 必须为 /：令牌既供 /web 下的前端使用，也供 /registry、/ai 等接口使用，限定前缀会导致接口收不到 Cookie 而报 401
        sendCookie(TOKEN_COOKIE_NAME, token, "/", (int) (tokenExpireMillis / 1000), cookieSamesite, request, response);
    }

    private String createToken(String user, String[] roles, String source, String credentialFingerprint) {
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put(USER, user);
            payload.put(ROLES, roles == null ? new String[0] : roles);
            payload.put(SOURCE, source);
            payload.put(FINGERPRINT, credentialFingerprint == null ? "" : credentialFingerprint);
            payload.put(EXPIRE, System.currentTimeMillis() + tokenExpireMillis);
            // 用结构化 JSON 承载，避免用户名/角色含分隔符时解析错位导致角色被篡改
            return tokenCipher.encrypt(json.toJson(payload));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public void sendCookie(String name, String value, String path, int age, String sameSite, HttpRequest request, HttpResponse response) {
        if (value == null) return; // 不能用 value.isEmpty() return，空串有业务意义，表示要清空 Cookie

        String cookie = "; Path=" + path + "; HttpOnly; SameSite=" + sameSite;

        // Max-Age=0 或负数：表示立即过期，常用于删除 Cookie
        cookie += "; Max-Age=" + age;

        // Secure 须依实际连接下发：配置写成 http 但经 TLS 反代访问时按 scheme 判定会漏发，
        // 可用 auth_cookie_secure=true/false 显式覆盖（auto 按请求 scheme）
        if ("true".equals(this.cookieSecure)) {
            cookie += "; Secure";
        } else if ("auto".equals(this.cookieSecure)) {
            // auto 时按请求 scheme 判定：https 时 Secure，http 时不设
            if ("https".equals(request.getScheme())) {
                cookie += "; Secure";
            }
        }

        // 追加而非覆盖：同一响应可能先后写 state 清理与登录令牌两个 Cookie
        response.addHeader("Set-Cookie", name + "=" + value + cookie)
                .header("Cache-Control", "no-store");
    }

    public String retrieveToken(HttpRequest request) {
        // 优先从 Cookie 中获取
        String token = request.getCookie(TOKEN_COOKIE_NAME);

        // 从 Bearer 中获取
        if (token == null || token.isEmpty()) {
            String header = request.getHeader("Authorization");
            if (header != null && header.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
                token = header.substring(BEARER_PREFIX.length()).trim();
            }
        }

        return token;
    }

    // 返回被吊销令牌的主体供审计使用；无令牌或伪造令牌返回 null
    public String revokeToken(HttpRequest request, HttpResponse response) {
        String token = retrieveToken(request);
        String user = null;
        // 仅吊销真实有效的令牌：伪造令牌不入表，防止未认证请求高频调用灌爆吊销表（内存 DoS）
        Map<String, Object> payload = token == null || token.isEmpty() ? null : parseToken(token);
        if (payload != null) {
            user = (String) payload.get(USER);

            // 令牌最长存活 tokenExpireMillis，吊销记录超过该时限即失去拦截意义，按需惰性清理
            long now = System.currentTimeMillis();
            revokedTokens.entrySet().removeIf(entry -> entry.getValue() < now);

            // 服务端注销
            revokedTokens.put(token, now + tokenExpireMillis);

            onlineSessions.remove(user, request);
        }

        // 无条件通知客户端注销并应答：无令牌/伪造令牌的请求同样不能悬空
        sendCookie(TOKEN_COOKIE_NAME, "", "/", 0, cookieSamesite, request, response);
        response.send("ok");
        return user;
    }

    private Map<String, Object> parseToken(String token) {
        try {
            Map<String, Object> map = json.fromJson(tokenCipher.decrypt(token), Map.class);
            if (map != null && map.get(EXPIRE) instanceof Number) {
                return map;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public Object[] verifyToken(String token, HttpRequest request, HttpResponse response) {
        if (token == null) return null;
        if (revokedTokens.containsKey(token)) return null;

        Map<String, Object> map = parseToken(token);
        if (map == null) return null;

        long expiresAt = ((Number) map.get(EXPIRE)).longValue();
        long left = expiresAt - System.currentTimeMillis();
        if (left <= 0) return null;

        String user = (String) map.get(USER);
        String[] roles = toRoles(map.get(ROLES));
        String source = map.get(SOURCE) instanceof String ? (String) map.get(SOURCE) : SOURCE_LOCAL;
        String credentialFingerprint = map.get(FINGERPRINT) instanceof String ? (String) map.get(FINGERPRINT) : "";

        // 本地账号逐请求回查用户缓存：账号需存在、启用且口令摘要指纹一致，角色取当前值
        if (SOURCE_LOCAL.equals(source)) {
            Properties account = userService == null ? null : userService.verifySessionUser(user, credentialFingerprint);
            if (account == null) return null;
            user = account.getProperty("name");
            roles = UserService.roles(account);
        } else if (!SOURCE_EXTERNAL.equals(source)) {
            return null;
        }

        // 滑动续期：仅对 Cookie 来源的会话重签（令牌等于 Cookie 值即来自 Cookie）；
        // Bearer 客户端不消费 Set-Cookie，避免把有效令牌扩散到无需该凭据的响应头
        if (left < tokenExpireMillis / 2 && token.equals(request.getCookie(TOKEN_COOKIE_NAME))) {
            sendToken(user, roles, source, credentialFingerprint, request, response);
        }

        onlineSessions.touch(user, request);

        return new Object[]{user, roles};
    }

    List<Map<String, Object>> listOnlineSessions() throws Exception {
        return onlineSessions.list();
    }

    private String[] toRoles(Object rolesObj) {
        if (rolesObj instanceof List) {
            List<String> list = (List<String>) rolesObj;
            return list.toArray(new String[0]);
        }
        if (rolesObj instanceof String) {
            String text = (String) rolesObj;
            return new String[]{text};
        }
        return new String[0];
    }
}
