package qingzhou.http.server.auth;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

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
    // 同一会话键的写节流窗口：在线状态只用于展示，窗口内的重复请求不必每次都读改写缓存
    // （redis 后端即每请求 2 次 RTT）。窗口远小于会话 TTL，节流不影响存活期续期与离线判定。
    private static final long TOUCH_THROTTLE_MILLIS = 5_000;
    private static final int MAX_THROTTLE_KEYS = 4096;

    private final Cache cache;
    private final Json json;
    private final Logger logger;
    private final long ttlMillis;

    private final long touchThrottleMillis;
    // 会话键 → 最近一次成功写缓存的时刻：仅用于节流判定，键均经认证后产生
    private final Map<String, Long> lastTouch = new ConcurrentHashMap<>();

    OnlineSessions(Cache cache, Json json, Logger logger, long ttlMillis) {
        this(cache, json, logger, ttlMillis, TOUCH_THROTTLE_MILLIS);
    }

    // 节流窗口可注入：生产用默认值，测试用小窗口以确定性验证累加语义
    OnlineSessions(Cache cache, Json json, Logger logger, long ttlMillis, long touchThrottleMillis) {
        this.cache = cache;
        this.json = json;
        this.logger = logger;
        this.ttlMillis = ttlMillis;
        this.touchThrottleMillis = touchThrottleMillis;
    }

    /**
     * 记录一次活动：会话键首次出现时记为登录时间，此后只更新最近活动与请求数，并重置存活期。
     * 读改写非原子，并发请求可能少计请求数；在线状态只用于展示，不作计量依据。
     * 同一键在节流窗口内只写一次，避免每个认证请求都产生缓存读写。
     */
    void touch(String user, HttpRequest request) {
        try {
            String ip = request.getRemoteHost();
            String userAgent = userAgent(request);
            String key = key(user, ip, userAgent);

            long now = System.currentTimeMillis();
            Long previous = lastTouch.get(key);
            if (previous != null && now - previous < touchThrottleMillis) return; // 窗口内已记过：跳过读改写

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
            lastTouch.put(key, now); // 写成功才记节流点：失败时下次请求重试
            if (lastTouch.size() > MAX_THROTTLE_KEYS) evictStaleTouches(now);
        } catch (Exception e) {
            logger.warn("Failed to record the online session: " + e);
        }
    }

    // 节流表只需保留窗口内的键：过期项对判定已无意义；窗口内仍超员（如单一主体轮换 UA）则整体清空兜底，
    // 节流短暂失效只增加几次缓存写，不影响正确性
    private void evictStaleTouches(long now) {
        lastTouch.values().removeIf(t -> now - t >= touchThrottleMillis);
        if (lastTouch.size() > MAX_THROTTLE_KEYS) lastTouch.clear();
    }

    /**
     * 登出即离线
     */
    void remove(String user, HttpRequest request) {
        if (user == null) return; // 令牌来自外部输入，主体可能缺失
        try {
            String key = key(user, request.getRemoteHost(), userAgent(request));
            cache.delete(key);
            lastTouch.remove(key); // 登出即清节流点：窗口内重新登录须立即记为在线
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

    private static String userAgent(HttpRequest request) {
        String userAgent = request.getHeader("User-Agent");
        if (userAgent == null) return "";
        return userAgent.length() > MAX_USER_AGENT_CHARS ? userAgent.substring(0, MAX_USER_AGENT_CHARS) : userAgent;
    }
}