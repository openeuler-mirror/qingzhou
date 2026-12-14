package qingzhou.app.redis;

import java.util.Map;

import qingzhou.api.ModelBase;
import qingzhou.app.redis.util.RedisUtil;

public class RedisModelBase extends ModelBase {

    protected RedisUtil getRedisUtil() {
        RedisUtil util = RedisApp.getRedisUtil();
        if (util == null) {
            throw new RuntimeException("请先切换到一个 Redis 实例");
        }
        return util;
    }

    protected void fillBaseMetrics(Map<String, String> data, Map<String, String> info) {
        data.put("totalKeys", info.getOrDefault("total_keys", "0"));
        data.put("connectedClients", info.getOrDefault("connected_clients", "0"));
        data.put("hitRate", info.getOrDefault("hit_rate", "0"));
    }
}
