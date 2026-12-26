package qingzhou.http.server.auth;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

import org.osgi.service.component.annotations.*;
import qingzhou.common.Configs;
import qingzhou.common.ContextPath;
import qingzhou.crypto.Cipher;
import qingzhou.crypto.Crypto;
import qingzhou.http.client.*;
import qingzhou.http.server.*;
import qingzhou.json.Json;
import qingzhou.logger.audit.AuditEvent;
import qingzhou.logger.audit.AuditLogger;

@Component(configurationPid = "qingzhou-http-server", configurationPolicy = ConfigurationPolicy.REQUIRE,
        property = {HttpHandler.HANDLE_PATH + "=" + OAuthHandler.ROOT_PATH,
                HttpHandler.HANDLE_PATH_ABSOLUTE + "=true",
                HttpHandler.HANDLE_NO_AUTH + "=true"})
public class OAuthHandler implements HttpHandler {
    public static final String ROOT_PATH = "/oauth";
    private static final String AUTHORIZE_PATH = ROOT_PATH + "/authorize";
    private static final String CALLBACK_PATH = ROOT_PATH + "/callback";
    private static final String WEB_PATH = "/web";

    private static final String CSRF_COOKIE_NAME = "oauth_csrf";
    private static final int CSRF_COOKIE_EXPIRE_SECONDS = 60;
    private static final String COOKIE_SAME_SITE = "Lax";

    @Reference
    private HttpClient httpClient;
    @Reference
    private Json json;
    @Reference
    private Crypto crypto;
    @Reference
    private TokenService tokenService;
    @Reference
    private AuditLogger auditLogger;

    private boolean enabled;
    // 全局挂载前缀：注册路径与 request.getPath() 均已剥离前缀，但浏览器侧 URL 与 Cookie Path 须带前缀
    private String contextPath;
    private String authorizationEndpoint;
    private String clientId;
    private String clientSecret;
    private String tokenEndpoint;
    private String userinfoEndpoint;
    private String scope;
    private String callbackUrl;
    private String usernameField;
    private String roleField;
    private List<String> grantedRoles;
    private boolean rolesFallback;
    // 本地管理员账号名：OAuth 主体与之重名时拒绝登录，避免身份混淆与会话存储串用
    private String localUsername;

    private Cipher tokenCipher;

    @Activate
    public void init(Map<String, String> config) {
        Configs configs = new Configs(config);
        enabled = configs.getOrDefault("auth_oauth_enabled", false);
        contextPath = ContextPath.normalize(configs.getOrDefault("context_path", ContextPath.DEFAULT));
        if (!enabled) return;

        authorizationEndpoint = configs.notBlank("auth_oauth_authorize_endpoint");
        clientId = configs.notBlank("auth_oauth_client_id");
        clientSecret = configs.notBlank("auth_oauth_client_secret"); // 安全考虑：此处不要解密
        tokenEndpoint = configs.notBlank("auth_oauth_token_endpoint");
        userinfoEndpoint = configs.notBlank("auth_oauth_userinfo_endpoint");
        usernameField = config.get("auth_oauth_userinfo_username_field");
        roleField = config.get("auth_oauth_userinfo_role_field");
        scope = config.get("auth_oauth_scope");
        // 角色 fail-closed：默认不授予任何角色，须由管理员显式配置 auth_oauth_roles 后 OAuth 用户才有权限，防止"能通过外部 IdP 认证即获得平台管理权限"
        grantedRoles = configs.splitList("auth_oauth_roles");
        localUsername = configs.getOrDefault("auth_username", "");
        // 兼容开关：默认 fail-closed，IdP 未断言角色时不授予；既有部署确需全量授予时显式开启
        rolesFallback = configs.getOrDefault("auth_oauth_roles_fallback", false);
        // 配置项为对外基址（不含挂载前缀），前缀按当前 context_path 补齐，否则 IdP 回调将落到无前缀路径
        String thisServerUrl = configs.notBlank("auth_oauth_this_server");
        callbackUrl = thisServerUrl.replaceAll("/$", "") + contextPath + CALLBACK_PATH;

        tokenCipher = crypto.getGlobalCipher();
    }

    @Override
    public void handle(HttpRequest request, HttpResponse response) throws Exception {
        if (!enabled) {
            response.status(404);
            return;
        }

        String path = request.getPath();
        if (path.endsWith("/")) path = path.substring(0, path.length() - 1); // 精确匹配，避免 /x/oauth/authorize 之类误命中
        if (path.equals(AUTHORIZE_PATH)) {
            String state = UUID.randomUUID().toString().replace("-", ""); // state 随每次授权请求随机生成并存入 Cookie，回调时比对，借用此机制防登录 CSRF
            // state Cookie 必须 Lax：回调是 IdP 发起的跨站顶级 GET 导航，Strict 不会被携带，登录必然失败
            // Cookie Path 必须带挂载前缀：否则回调请求的路径不在该 Path 之内，state 无法随请求回传
            tokenService.sendCookie(CSRF_COOKIE_NAME, state, contextPath + ROOT_PATH, CSRF_COOKIE_EXPIRE_SECONDS, COOKIE_SAME_SITE, request, response);
            response.redirect(buildAuthorizationUrl(state));
        } else if (path.equals(CALLBACK_PATH)) {
            callback(request, response);
        } else {
            response.status(400);
        }
    }

    private String buildAuthorizationUrl(String state) {
        StringBuilder url = new StringBuilder(authorizationEndpoint)
                .append("?response_type=code")
                .append("&client_id=").append(encode(clientId))
                .append("&redirect_uri=").append(encode(callbackUrl))
                .append("&state=").append(encode(state));
        if (scope != null) url.append("&scope=").append(encode(scope));
        return url.toString();
    }

    private String encode(String val) {
        try {
            return URLEncoder.encode(val, StandardCharsets.UTF_8.name());
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    private void callback(HttpRequest request, HttpResponse response) throws Exception {
        String csrfToken = request.getParameter("state"); // OAUTH 协议要求 state 必须传递
        if (csrfToken == null || !csrfToken.equals(request.getCookie(CSRF_COOKIE_NAME))) {
            audit("", false, "oauth state invalid", request);
            response.status(400); // 拦截 csrf 攻击
            return;
        }
        // state 一次性使用：校验通过立即作废 Cookie，防止 csrfCookieExpireSeconds 秒窗口内被重复提交
        tokenService.sendCookie(CSRF_COOKIE_NAME, "", contextPath + ROOT_PATH, 0, COOKIE_SAME_SITE, request, response);

        String code = request.getParameter("code");
        if (code == null) {
            audit("", false, "oauth code missing", request);
            response.status(400);
            return;
        }

        String accessToken = exchangeCodeForAccessToken(code, response);
        if (accessToken == null) {
            audit("", false, "oauth token exchange failed", request);
            return;
        }

        Map<String, Object> userInfo = getUserInfo(accessToken);
        String user = userInfo == null ? null : pickUsername(userInfo);
        if (user == null) {
            audit("", false, "oauth userinfo invalid", request);
            response.status(500);
            return;
        }
        // 与本地管理员账号隔离：重名会混淆审计/在线会话，且 ConversationApi 以 principal 为 userId，
        // 重名将共享本地管理员的 AI 会话存储。本地登录按精确比对认用户名，此处同口径拒绝重名
        if (!localUsername.isEmpty() && localUsername.equals(user)) {
            audit(user, false, "oauth username conflicts with local account", request);
            response.status(403).send("oauth username conflicts with local account");
            return;
        }

        tokenService.sendToken(user, resolveRoles(pickRoles(userInfo)), TokenService.SOURCE_EXTERNAL, "",
                request, response);
        audit(user, true, "oauth", request);
        response.redirect(contextPath + WEB_PATH); // 管控台前端入口，前端资源与接口分处不同路径，登录后须回到此处
    }

    private void audit(String actor, boolean success, String detail, HttpRequest request) {
        auditLogger.record(AuditEvent.of(actor, "login", "auth", actor, success,
                request.getRemoteHost(), request.getTraceId(), detail, request.getHeader("User-Agent")));
    }

    private String exchangeCodeForAccessToken(String code, HttpResponse response) throws Exception {
        Map<String, String> params = new HashMap<>();
        params.put("grant_type", "authorization_code");
        params.put("code", code);
        params.put("client_id", clientId);
        params.put("redirect_uri", callbackUrl); // RFC 6749：token 请求的 redirect_uri 必须与授权请求完全一致
        params.put("client_secret", tokenCipher.tryDecrypt(clientSecret, "qingzhou-http-server.auth_client_secret"));

        Response tokenResponse = httpClient.send(
                httpClient.buildRequest(tokenEndpoint).method(HttpMethod.POST).params(params));
        byte[] tokenBodyBytes = tokenResponse.getBody();
        if (tokenBodyBytes == null) {
            // 上游未返回响应体：固定文案回浏览器，避免 NPE 且不外泄内部信息
            response.status(403).send("token exchange failed");
            return null;
        }
        String tokenBodyText = new String(tokenBodyBytes, StandardCharsets.UTF_8);
        Map tokenBody = json.fromJson(tokenBodyText, Map.class);
        // 非 JSON 响应（如网关 HTML 错误页）fromJson 返回 null，须与 error 响应一并走失败路径，否则 NPE
        if (tokenResponse.getStatus() != 200 || tokenBody == null || tokenBody.get("error") != null) {
            // 固定文案回浏览器：上游 token 端点的原文可能含 IdP 内部信息，不应外泄
            response.status(403).send("token exchange failed");
            return null;
        }

        // 优先走 userinfo endpoint（由授权服务器校验 access_token，身份可信）
        return (String) tokenBody.get("access_token");
    }

    /**
     * 身份必须由授权服务器校验：只接受 userinfo endpoint 返回的 sub。
     * 不接受未验签的 id_token——其 payload 可任意伪造，据此登录等同于身份可被直接接管。
     */
    private Map<String, Object> getUserInfo(String accessToken) throws Exception {
        if (accessToken != null && userinfoEndpoint != null && !userinfoEndpoint.isEmpty()) {
            Response resp = httpClient.send(httpClient.buildRequest(userinfoEndpoint)
                    .header("Authorization", "Bearer " + accessToken));
            if (resp.getStatus() == 200) {
                return json.fromJson(new String(resp.getBody(), StandardCharsets.UTF_8), Map.class);
            }
        }
        return null;
    }

    private String pickUsername(Map<String, Object> map) {
        // 身份标识优先取稳定字段：sub 为 OIDC 唯一标识，name 是用户可改的显示名；
        // name 仅作最后兜底，避免可变显示名被当作会话主体导致身份混淆
        String[] tryUserNames = {usernameField,
                "userName",
                "preferred_username", // OIDC 标准 scope=profile 时属性，服务器决定是否有值
                "sub", // OIDC scope=openid 标准属性，唯一且稳定的身份标识
                "name" // OIDC 标准 scope=profile 时属性，用户可改的显示名
        };
        for (String field : tryUserNames) {
            if (field == null || field.isEmpty()) continue;
            String val = trimToNull(map.get(field));
            if (val != null) return val;
        }
        return null;
    }

    private List<String> pickRoles(Map<String, Object> map) {
        String[] tryRoles = {roleField,
                "roleName", // 本项目接入管理应用 userinfo 的角色属性名
                "role",
                "roles"
        };
        for (String field : tryRoles) {
            if (field == null || field.isEmpty()) continue;
            List<String> roles = toRoles(map.get(field));
            if (!roles.isEmpty()) return roles;
        }
        return Collections.emptyList();
    }

    // userinfo 的角色可能是 JSON 数组，也可能是逗号分隔字符串，两种形态都须归一为角色列表
    private List<String> toRoles(Object val) {
        if (val instanceof Collection) {
            List<String> roles = new ArrayList<>();
            for (Object item : (Collection<?>) val) {
                String role = trimToNull(item);
                if (role != null) roles.add(role);
            }
            return roles;
        }
        String text = trimToNull(val);
        if (text == null) return Collections.emptyList();
        return Arrays.asList(text.split("\\s*,\\s*"));
    }

    /**
     * 授予角色以本地 auth_oauth_roles 为准，IdP 提供的角色名只做过滤：
     * IdP 侧角色可被其用户自行改写，直接采信等于"能通过外部认证即获得任意平台角色"。
     * IdP 未提供角色时默认不授予；既有部署确需全量授予时由 auth_oauth_roles_fallback 显式开启。
     */
    private String[] resolveRoles(List<String> idpRoles) {
        if (idpRoles.isEmpty()) {
            return rolesFallback ? grantedRoles.toArray(new String[0]) : new String[0];
        }
        List<String> roles = new ArrayList<>();
        for (String role : grantedRoles) {
            if (idpRoles.contains(role)) roles.add(role);
        }
        return roles.toArray(new String[0]);
    }

    private String trimToNull(Object val) {
        if (val == null) return null;
        String s = String.valueOf(val).trim();
        return s.isEmpty() ? null : s;
    }
}
