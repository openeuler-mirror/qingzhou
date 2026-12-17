package qingzhou.http.server.auth;

import java.io.File;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.crypto.impl.CryptoImpl;
import qingzhou.http.server.HttpRequest;
import qingzhou.json.impl.JsonImpl;
import qingzhou.store.impl.memory.MemoryCache;

/**
 * 在线会话的语义：同一来源的多次活动归为一条会话、登录时间只记首次、登出即移除。
 */
public class OnlineSessionsTest {
    @Test
    public void touch_mergesSameSourceAndKeepsLoginTime() throws Exception {
        OnlineSessions sessions = build(false);
        sessions.touch("admin", request("10.0.0.1", "Chrome", null));
        Thread.sleep(5);
        sessions.touch("admin", request("10.0.0.1", "Chrome", null));
        sessions.touch("admin", request("10.0.0.2", "Firefox", null)); // 另一来源：独立会话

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

        sessions.remove("admin", request("10.0.0.1", "Chrome", null));
        Assert.assertEquals(sessions.list().size(), 1, "登出即离线");
    }

    @Test
    public void clientIp_usesForwardedForOnlyWhenTrusted() throws Exception {
        OnlineSessions untrusted = build(false);
        untrusted.touch("admin", request("10.0.0.1", "Chrome", "203.0.113.7"));
        Assert.assertEquals(untrusted.list().get(0).get("ip"), "10.0.0.1",
                "未开启信任代理时不得采信客户端可伪造的头");

        OnlineSessions trusted = build(true);
        trusted.touch("admin", request("10.0.0.1", "Chrome", "203.0.113.7, 10.0.0.1"));
        Assert.assertEquals(trusted.list().get(0).get("ip"), "203.0.113.7");
    }

    private static OnlineSessions build(boolean trustProxy) throws Exception {
        CryptoImpl crypto = new CryptoImpl();
        Map<String, String> config = new HashMap<>();
        config.put("qingzhou.instance", new File("/tmp").getAbsolutePath());
        config.put("qingzhou.version", "1.0");
        crypto.init(config);

        JsonImpl json = new JsonImpl();
        json.init();

        return new OnlineSessions(new MemoryCache(), json, crypto.getMessageDigest(), 60_000, trustProxy);
    }

    private static HttpRequest request(String ip, String userAgent, String forwardedFor) {
        return (HttpRequest) Proxy.newProxyInstance(OnlineSessionsTest.class.getClassLoader(),
                new Class[]{HttpRequest.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getRemoteHost":
                            return ip;
                        case "getHeader":
                            return "User-Agent".equals(args[0]) ? userAgent : forwardedFor;
                        default:
                            return null;
                    }
                });
    }
}
