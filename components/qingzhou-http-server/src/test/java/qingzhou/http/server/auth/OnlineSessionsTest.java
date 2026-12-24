package qingzhou.http.server.auth;

import java.lang.reflect.Proxy;
import java.util.*;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.http.server.HttpRequest;
import qingzhou.json.impl.JsonImpl;
import qingzhou.logger.impl.LoggerImpl;
import qingzhou.store.impl.memory.MemoryCache;

/**
 * 在线会话的语义：同一来源的多次活动归为一条会话、登录时间只记首次、登出即移除。
 */
public class OnlineSessionsTest {
    @Test
    public void touch_mergesSameSourceAndKeepsLoginTime() throws Exception {
        OnlineSessions sessions = build(30);
        sessions.touch("admin", request("10.0.0.1", "Chrome"));
        Thread.sleep(40); // 跨过节流窗口，第二次活动才会真正写缓存
        sessions.touch("admin", request("10.0.0.1", "Chrome"));
        sessions.touch("admin", request("10.0.0.2", "Firefox")); // 另一来源：独立会话

        List<Map<String, Object>> list = sessions.list();
        Assert.assertEquals(list.size(), 2);
        Map<String, Object> latest = list.get(0);
        Assert.assertEquals(latest.get("username"), "admin");
        Assert.assertEquals(latest.get("ip"), "10.0.0.2");
        Assert.assertEquals(latest.get("userAgent"), "Firefox");
        Assert.assertEquals(((Number) latest.get("requests")).longValue(), 1L);

        Map<String, Object> merged = list.get(1);
        Assert.assertEquals(merged.get("ip"), "10.0.0.1");
        Assert.assertEquals(((Number) merged.get("requests")).longValue(), 2L, "同一来源的多次活动应累加请求数");
        Assert.assertTrue(((Number) merged.get("loginTime")).longValue() < ((Number) merged.get("lastActiveTime")).longValue(),
                "登录时间只记首次，后续活动不得改写");

        sessions.remove("admin", request("10.0.0.1", "Chrome"));
        Assert.assertEquals(sessions.list().size(), 1, "登出即离线");
    }

    @Test
    public void touch_throttlesWithinWindowAndReloginIsImmediate() throws Exception {
        OnlineSessions sessions = build(60_000); // 大窗口：窗口内的重复活动应被节流
        sessions.touch("admin", request("10.0.0.1", "Chrome"));
        sessions.touch("admin", request("10.0.0.1", "Chrome"));
        sessions.touch("admin", request("10.0.0.1", "Chrome"));

        List<Map<String, Object>> list = sessions.list();
        Assert.assertEquals(list.size(), 1);
        Assert.assertEquals(((Number) list.get(0).get("requests")).longValue(), 1L, "节流窗口内的重复请求不重复写缓存");

        // 登出清节流点：窗口内重新登录须立即记为在线，而非等到窗口结束
        sessions.remove("admin", request("10.0.0.1", "Chrome"));
        Assert.assertEquals(sessions.list().size(), 0);
        sessions.touch("admin", request("10.0.0.1", "Chrome"));
        Assert.assertEquals(sessions.list().size(), 1, "登出后重新登录不受节流窗口阻挡");
    }

    private static OnlineSessions build(long touchThrottleMillis) {
        JsonImpl json = new JsonImpl();
        json.init();

        LoggerImpl logger = new LoggerImpl();
        Map<String, Object> loggerConfig = new HashMap<>();
        loggerConfig.put("loggers", "default");
        logger.init(loggerConfig);

        return new OnlineSessions(new MemoryCache(), json, logger, 60_000, touchThrottleMillis);
    }

    private static HttpRequest request(String ip, String userAgent) {
        return (HttpRequest) Proxy.newProxyInstance(OnlineSessionsTest.class.getClassLoader(),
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
}
