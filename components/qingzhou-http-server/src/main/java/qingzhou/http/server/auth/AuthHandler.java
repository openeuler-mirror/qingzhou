package qingzhou.http.server.auth;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Reference;
import qingzhou.common.Configs;
import qingzhou.common.CounterLockout;
import qingzhou.crypto.Crypto;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.http.server.impl.HttpMetrics;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.logger.audit.AuditEvent;
import qingzhou.logger.audit.AuditLogger;

@Component(configurationPid = "qingzhou-http-server", configurationPolicy = ConfigurationPolicy.REQUIRE,
        property = {HttpHandler.HANDLE_PATH + "=" + AuthHandler.ROOT_PATH,
                HttpHandler.HANDLE_PATH_ABSOLUTE + "=true",
                HttpHandler.HANDLE_NO_AUTH + "=true"},
        service = {HttpHandler.class, AuthHandler.class}) // 登录锁定表只属本类，指标抓取须按实现类引用
public class AuthHandler implements HttpHandler {
    public static final String ROOT_PATH = "/auth";
    private static final String LOGIN_PATH = ROOT_PATH + "/login";
    private static final String LOGOUT_PATH = ROOT_PATH + "/logout";
    private static final String SESSION_PATH = ROOT_PATH + "/session";
    private static final String ONLINE_PATH = ROOT_PATH + "/online";
    // 凭据长度上限：慢哈希成本随长度增长，免认证端点上超长凭据即 CPU 放大攻击，超长直接按无效处理
    private static final int MAX_CREDENTIAL_CHARS = 1024;

    private final Crypto crypto;
    @Reference
    private TokenService tokenService;
    @Reference
    private Json json;
    @Reference
    private Logger logger;
    @Reference
    private AuditLogger auditLogger;

    private String username;
    private String passwordDigest;
    private String[] roles;
    private List<String> onlineRoles;

    private boolean totpEnabled;
    private String totpSecret;

    private CounterLockout ipUserLockout;
    // 独立按来源计数：仅按「来源+用户名」计数时，轮换用户名即可重置预算
    private CounterLockout ipLockout;

    @Activate
    public AuthHandler(@Reference Crypto crypto, Map<String, String> config) {
        this.crypto = crypto;
        init(config);
    }

    private void init(Map<String, String> config) {
        Configs configs = new Configs(config);
        username = configs.notBlank("auth_username");
        passwordDigest = configs.get("auth_password"); // null 表示 agent 进程，拒绝一切登录
        roles = configs.splitList("auth_roles").toArray(new String[0]);

        // 在线用户含账号与来源地址，只允许配置的角色查看；缺省 * 表示所有已登录用户
        List<String> onlineRoles = configs.splitList("online_roles");
        this.onlineRoles = onlineRoles.isEmpty() ? Collections.singletonList("*") : onlineRoles;

        totpEnabled = configs.getOrDefault("auth_totp_enabled", false);
        if (totpEnabled) {
            totpSecret = configs.notBlank("auth_totp_secret"); // 安全考虑：此处不要解密
        }

        int maxFailures = configs.atLeast("auth_max_failures", 1, 5);
        long lockMillis = configs.atLeast("auth_lock_seconds", 1, 300) * 1000L;
        ipUserLockout = new CounterLockout(maxFailures, lockMillis, 10_000);
        // 来源级阈值放宽：NAT 下多用户共享出口地址，过严会误锁正常用户
        int maxIpFailures = configs.atLeast("auth_ip_max_failures", 1, 20);
        ipLockout = new CounterLockout(maxIpFailures, lockMillis, 10_000);
    }

    @Override
    public void handle(HttpRequest request, HttpResponse response) throws Exception {
        String path = request.getPath();
        if (path.endsWith("/")) path = path.substring(0, path.length() - 1); // 精确匹配，避免 /x/auth/login 之类误命中
        boolean isPost = "POST".equals(request.getMethod());
        switch (path) {
            case LOGIN_PATH:
                // 凭据只允许经 POST 请求体传递
                if (!isPost || request.getRawUri().contains("?")) { // 防止密码进入 URL/访问日志；
                    response.status(400);
                    return;
                }
                login(request, response);
                break;
            case LOGOUT_PATH:
                // 登出限定 POST：防跨站 GET 触发登出（logout CSRF）
                if (!isPost) {
                    response.status(400);
                    return;
                }
                logout(request, response);
                break;
            case SESSION_PATH:
                session(request, response);
                break;
            case ONLINE_PATH:
                if (!"GET".equals(request.getMethod())) {
                    response.status(400);
                    return;
                }
                online(request, response);
                break;
            default:
                response.status(404);
        }
    }

    private void login(HttpRequest request, HttpResponse response) {
        String reqUser = request.getParameter("username");
        String ip = request.getRemoteHost();
        if (reqUser != null && reqUser.length() > 128) {
            audit("", "login", false, "username too long", request); // 不回显超长输入
            response.status(401).send("invalid username or password");
            return;
        }
        String lockKey = ip + '\0' + (reqUser == null ? "" : reqUser);
        if (ipUserLockout.isLocked(lockKey) || ipLockout.isLocked(ip)) {
            HttpMetrics.authFailure("login_lockout");
            audit(reqUser, "login", false, "locked out", request);
            response.status(429).send("too many login failures, try again later");
            return;
        }

        String reqPass = request.getParameter("password");
        boolean verified = verifyUserPassword(reqUser, reqPass);
        if (!verified) {
            HttpMetrics.authFailure("password");
            ipUserLockout.record(lockKey);
            ipLockout.record(ip);
            audit(reqUser, "login", false, "invalid credentials", request);
            response.status(401).send("invalid username or password");
            return;
        }

        if (totpEnabled) {
            String code = request.getParameter("code");
            if (code == null || code.isEmpty()) {
                audit(reqUser, "login", false, "totp code required", request); // 请求不完整，不计入失败
                response.status(401).send("totp code required");
                return;
            }
            if (!verifyCode(code, response)) {
                HttpMetrics.authFailure("totp");
                ipUserLockout.record(lockKey);
                ipLockout.record(ip);
                audit(reqUser, "login", false, "invalid totp code", request);
                return;
            }
        }

        ipUserLockout.clear(lockKey);
        ipLockout.clear(ip);
        tokenService.sendToken(reqUser, roles, request, response);
        audit(reqUser, "login", true, "", request);
    }

    /**
     * 会话探测：前端路由守卫与用户名展示的唯一依据
     * （会话 cookie 为 HttpOnly，前端无法自行判断登录态，OAuth 回调后更是如此）
     */
    private void session(HttpRequest request, HttpResponse response) throws Exception {
        Object[] userRoles = tokenService.verifyToken(tokenService.retrieveToken(request), request, response);
        if (userRoles == null) {
            response.status(401);
            return;
        }
        Map<String, Object> body = new HashMap<>();
        body.put("username", userRoles[0]);
        body.put("roles", userRoles[1]);
        response.contentTypeJsonUtf8().send(json.toJson(body));
    }

    /**
     * 在线用户：/auth 整段免认证，且路由按最长前缀独占匹配（无法另注册 /auth/online），故此处自行校验令牌与角色。
     */
    private void online(HttpRequest request, HttpResponse response) throws Exception {
        Object[] userRoles = tokenService.verifyToken(tokenService.retrieveToken(request), request, response);
        if (userRoles == null) {
            response.status(401);
            return;
        }
        String[] roles = (String[]) userRoles[1];
        if (!onlineRoles.contains("*") && (roles == null || Collections.disjoint(onlineRoles, Arrays.asList(roles)))) {
            response.status(403).send("Forbidden");
            return;
        }

        List<Map<String, Object>> items = tokenService.listOnlineSessions();
        Map<String, Object> data = new HashMap<>();
        data.put("total", items.size());
        data.put("items", items);
        response.contentTypeJsonUtf8().send(json.toJson(Collections.singletonMap("data", data)));
    }

    public boolean verifyUserPassword(String reqUser, String reqPass) {
        if (reqPass == null) reqPass = ""; // null 会让 matches 抛 NPE 变 500，泄露「用户名有效」信号；按空凭据处理
        if (reqPass.length() > MAX_CREDENTIAL_CHARS) return false;

        if (passwordDigest == null || passwordDigest.trim().isEmpty()) {
            return false; // 拒绝不设置密码登录，防手误
        }

        return Objects.equals(reqUser, username)
                & // 用户名错误也执行等价慢哈希：抹平与「密码错误」的响应时序差，防用户名枚举
                crypto.getMessageDigest().matches(reqPass, passwordDigest);
    }

    private boolean verifyCode(String code, HttpResponse response) {
        try {
            if (crypto.getTotp().verifyCodeWithReplayGuard(
                    crypto.getGlobalCipher().tryDecrypt(totpSecret, "qingzhou-http-server.auth_totp_secret"), code)) {
                return true;
            }
        } catch (Exception e) {
            logger.error("TOTP authentication failed. Please verify whether the secret key is configured correctly.");
        }
        response.status(401).send("invalid totp code");
        return false;
    }

    private void logout(HttpRequest request, HttpResponse response) {
        String actor = tokenService.getPrincipal(request);
        tokenService.revokeToken(request, response);
        audit(actor, "logout", true, "", request);
    }

    private void audit(String actor, String action, boolean success, String detail, HttpRequest request) {
        auditLogger.record(AuditEvent.of(actor, action, "auth", actor, success,
                request.getRemoteHost(), request.getTraceId(), detail, request.getHeader("User-Agent")));
    }

    // 两个锁定器分列「来源+用户名」与「来源」：任一误锁都会拒掉正常登录，须分别可见；指标出口在 impl 包
    public int lockedLoginCount() {
        return ipUserLockout.lockedCount() + ipLockout.lockedCount();
    }
}
