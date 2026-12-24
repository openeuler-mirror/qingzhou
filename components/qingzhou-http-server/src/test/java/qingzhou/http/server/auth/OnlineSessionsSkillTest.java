package qingzhou.http.server.auth;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import qingzhou.ai.ToolInterceptor;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.auth.ai.OnlineSessionsGuard;
import qingzhou.http.server.auth.ai.OnlineSessionsTool;
import qingzhou.json.impl.JsonImpl;
import qingzhou.logger.impl.LoggerImpl;
import qingzhou.store.impl.memory.MemoryCache;

/**
 * 在线用户 AI 技能：online_roles 闸门（与 HTTP 同口径）、工具数据出口、拦截器放行/拒绝。
 */
public class OnlineSessionsSkillTest {
    private JsonImpl json;
    private LoggerImpl logger;

    @BeforeMethod
    public void setUp() {
        json = new JsonImpl();
        json.init();
        logger = new LoggerImpl();
        Map<String, Object> loggerConfig = new HashMap<>();
        loggerConfig.put("loggers", "default");
        logger.init(loggerConfig);
    }

    private AuthHandler authHandler(String onlineRoles, OnlineSessions sessions) throws Exception {
        Map<String, String> config = new HashMap<>();
        config.put("auth_username", "admin");
        config.put("online_roles", onlineRoles);
        AuthHandler handler = new AuthHandler(null, config); // crypto 仅登录校验使用，本测试不触达
        TokenService tokenService = new TokenService();
        set(tokenService, "onlineSessions", sessions);
        set(handler, "tokenService", tokenService);
        return handler;
    }

    private OnlineSessions sessions() {
        return new OnlineSessions(new MemoryCache(), json, logger, 60_000);
    }

    private OnlineSessionsTool tool(AuthHandler handler) throws Exception {
        OnlineSessionsTool tool = new OnlineSessionsTool();
        set(tool, "json", json);
        set(tool, "authHandler", handler);
        return tool;
    }

    private OnlineSessionsGuard guard(AuthHandler handler) throws Exception {
        OnlineSessionsGuard guard = new OnlineSessionsGuard();
        set(guard, "authHandler", handler);
        return guard;
    }

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static HttpRequest request(String ip, String userAgent) {
        return (HttpRequest) Proxy.newProxyInstance(OnlineSessionsSkillTest.class.getClassLoader(),
                new Class[]{HttpRequest.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getRemoteHost":
                            return ip;
                        case "getHeader":
                            return "User-Agent".equals(args[0]) ? userAgent : null;
                        default:
                            return null;
                    }
                });
    }

    // ---- isOnlineAllowed：online_roles 闸门 ----

    @Test
    public void isOnlineAllowed_wildcardRequiresLogin() throws Exception {
        AuthHandler h = authHandler("*", sessions());
        Assert.assertTrue(h.isOnlineAllowed("u", new String[]{"viewer"}));
        Assert.assertFalse(h.isOnlineAllowed(null, new String[]{"viewer"}));
    }

    @Test
    public void isOnlineAllowed_specificRoles() throws Exception {
        AuthHandler h = authHandler("admin,auditor", sessions());
        Assert.assertTrue(h.isOnlineAllowed("u", new String[]{"auditor"}));
        Assert.assertFalse(h.isOnlineAllowed("u", new String[]{"viewer"}));
        Assert.assertFalse(h.isOnlineAllowed("u", null));
        Assert.assertTrue(h.isOnlineAllowed(null, new String[]{"admin"})); // 非 * 时只看角色
    }

    // ---- 工具：与 HTTP 同一数据出口 ----

    @Test
    @SuppressWarnings("unchecked")
    public void tool_returnsTotalAndItems() throws Exception {
        OnlineSessions sessions = sessions();
        sessions.touch("admin", request("10.0.0.1", "Chrome"));
        sessions.touch("admin", request("10.0.0.2", "Firefox")); // 另一来源：独立会话

        Map<String, Object> data = json.fromJson(tool(authHandler("*", sessions)).invoke(null), Map.class);
        Assert.assertEquals(((Number) data.get("total")).intValue(), 2);
        List<Map<String, Object>> items = (List<Map<String, Object>>) data.get("items");
        Assert.assertEquals(items.size(), 2);
        Assert.assertEquals(items.get(0).get("username"), "admin");
        Assert.assertEquals(items.get(0).get("ip"), "10.0.0.2"); // 最近活动在前
        Assert.assertNotNull(items.get(0).get("loginTime"));
        Assert.assertNotNull(items.get(0).get("lastActiveTime"));
    }

    @Test
    public void tool_emptyWhenNoSession() throws Exception {
        Map<String, Object> data = json.fromJson(tool(authHandler("*", sessions())).invoke(null), Map.class);
        Assert.assertEquals(((Number) data.get("total")).intValue(), 0);
    }

    // ---- 拦截器：fail-closed，不拦其他工具 ----

    private static ToolInterceptor.InterceptorContext ctx(String principal, String[] roles) {
        return new ToolInterceptor.InterceptorContext() {
            public String getPrincipal() { return principal; }
            public String[] getRoles() { return roles; }
            public String getClientIp() { return "10.0.0.1"; }
            public String getUserAgent() { return "test"; }
            public String getTraceId() { return "t1"; }
        };
    }

    @Test
    public void guard_allowsAuthorizedAndDeniesOthers() throws Exception {
        OnlineSessionsGuard g = guard(authHandler("admin", sessions()));
        Assert.assertNull(g.intercept(OnlineSessionsTool.TOOL_NAME, null, ctx("u", new String[]{"admin"})));
        Assert.assertNotNull(g.intercept(OnlineSessionsTool.TOOL_NAME, null, ctx("u", new String[]{"viewer"})));
    }

    @Test
    public void guard_ignoresOtherTools() throws Exception {
        OnlineSessionsGuard g = guard(authHandler("admin", sessions()));
        Assert.assertNull(g.intercept("SomeOtherTool", null, ctx("u", new String[]{"viewer"})));
    }
}