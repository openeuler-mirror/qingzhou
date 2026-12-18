package qingzhou.http.server.auth;

import java.util.*;

import qingzhou.http.server.HttpRequest;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.store.Cache;

/**
 * 在线会话：令牌校验通过即记一笔，存活期与令牌有效期一致，到期自然视为离线。
 * <p>
 * 存储用内置 store 的 Cache：memory 后端即进程内（重启清空、只含本实例），redis 后端跨实例共享。
 * 键为「账号 + 来源地址 + User-Agent」而非令牌：滑动续期会换令牌，换令牌不应算作新会话。
 * <p>
 * 在线记录是旁路：存储不可用时只记日志，不得影响认证与登出。
 */
class OnlineSessions {
    static final String CACHE_NAME = "online";
    private static final int MAX_USER_AGENT_CHARS = 256;

    private final Cache cache;
    private final Json json;
    private final Logger logger;
    private final long ttlMillis;
    private final boolean trustProxy;

    OnlineSessions(Cache cache, Json json, Logger logger, long ttlMillis, boolean trustProxy) {
        this.cache = cache;
        this.json = json;
        this.logger = logger;
        this.ttlMillis = ttlMillis;
        this.trustProxy = trustProxy;
    }

    /**
     * 记录一次活动：会话键首次出现时记为登录时间，此后只更新最近活动与请求数，并重置存活期。
     * 读改写非原子，并发请求可能少计请求数；在线状态只用于展示，不作计量依据。
     */
    void touch(String user, HttpRequest request) {
        try {
            String ip = clientIp(request);
            String userAgent = userAgent(request);
            String key = key(user, ip, userAgent);

            long now = System.currentTimeMillis();
            Map<String, Object> session = read(key);
            if (session == null) {
                session = new HashMap<>();
                session.put("username", user);
                session.put("ip", ip);
                session.put("userAgent", userAgent);
                session.put("loginTime", now);
                session.put("requests", 0L);
            }
            session.put("lastActiveTime", now);
            session.put("requests", ((Number) session.get("requests")).longValue() + 1);

            cache.put(key, json.toJson(session), ttlMillis);
        } catch (Exception e) {
            logger.warn("Failed to record the online session: " + e);
        }
    }

    /**
     * 登出即离线
     */
    void remove(String user, HttpRequest request) {
        if (user == null) return; // 令牌来自外部输入，主体可能缺失
        try {
            cache.delete(key(user, clientIp(request), userAgent(request)));
        } catch (Exception e) {
            logger.warn("Failed to remove the online session: " + e);
        }
    }

    /**
     * 未过期的会话，按最近活动倒序
     */
    List<Map<String, Object>> list() throws Exception {
        List<Map<String, Object>> sessions = new ArrayList<>();
        for (String key : cache.keys()) {
            Map<String, Object> session = read(key);
            if (session != null) sessions.add(session);
        }
        sessions.sort((a, b) -> Long.compare(((Number) b.get("lastActiveTime")).longValue(),
                ((Number) a.get("lastActiveTime")).longValue()));
        return sessions;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> read(String key) throws Exception {
        String raw = cache.get(key);
        return raw == null ? null : json.fromJson(raw, Map.class);
    }

    private static String key(String user, String ip, String userAgent) {
        return user + '|' + ip + '|' + userAgent;
    }

    private String clientIp(HttpRequest request) {
        if (trustProxy) { // 仅在确认前置代理会覆写该头时开启，否则来源地址可被伪造
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.trim().isEmpty()) {
                int comma = forwarded.indexOf(',');
                return (comma < 0 ? forwarded : forwarded.substring(0, comma)).trim();
            }
        }
        String remote = request.getRemoteHost();
        return remote == null ? "" : remote;
    }

    private static String userAgent(HttpRequest request) {
        String userAgent = request.getHeader("User-Agent");
        if (userAgent == null) return "";
        return userAgent.length() > MAX_USER_AGENT_CHARS ? userAgent.substring(0, MAX_USER_AGENT_CHARS) : userAgent;
    }
}