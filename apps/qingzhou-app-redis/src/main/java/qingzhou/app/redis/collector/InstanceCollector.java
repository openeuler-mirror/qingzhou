package qingzhou.app.redis.collector;

import java.util.Map;

import qingzhou.app.redis.RedisApp;
import qingzhou.app.redis.store.MetricsStore;
import qingzhou.app.redis.util.RedisUtil;

public class InstanceCollector {

    private final MetricsStore metricsStore;

    public InstanceCollector(MetricsStore metricsStore) {
        this.metricsStore = metricsStore;
    }

    public void collect() {
        RedisUtil util = RedisApp.getRedisUtil();
        if (util == null || !util.isConnected()) {
            return;
        }
        try {
            Map<String, String> info = util.getAggregatedInfo();
            long now = System.currentTimeMillis();
            record("redis.used_memory", info.get("used_memory"), now);
            record("redis.used_memory_rss", info.get("used_memory_rss"), now);
            record("redis.connected_clients", info.get("connected_clients"), now);
            record("redis.instantaneous_ops_per_sec", info.get("instantaneous_ops_per_sec"), now);
            record("redis.keyspace_hits", info.get("keyspace_hits"), now);
            record("redis.keyspace_misses", info.get("keyspace_misses"), now);
            record("redis.expired_keys", info.get("expired_keys"), now);
            record("redis.evicted_keys", info.get("evicted_keys"), now);
            record("redis.total_keys", info.get("total_keys"), now);
            record("redis.rejected_connections", info.get("rejected_connections"), now);
            record("redis.hit_rate", info.get("hit_rate"), now);
            record("redis.mem_fragmentation_ratio", info.get("mem_fragmentation_ratio"), now);


            long latency = util.latencyPing();
            metricsStore.record("redis.latency_ms", latency, now);
            collectTopology(util, now);
        } catch (Exception e) {
        }
    }

    private void collectTopology(RedisUtil util, long now) {
        String topology = RedisApp.getCurrentTopology();
        if (topology == null) return;
        try {
            if ("cluster".equals(topology)) {
                String cluster = util.clusterInfo();
                if (cluster == null) return;
                record("redis.cluster_known_nodes", kv(cluster, "cluster_known_nodes"), now);
                long assigned = parseLong(kv(cluster, "cluster_slots_assigned"));
                long ok = parseLong(kv(cluster, "cluster_slots_ok"));
                if (assigned > 0) {
                    metricsStore.record("redis.cluster_slots_ok_ratio", (double) ok * 100 / assigned, now);
                }
            } else if ("replication".equals(topology) || "sentinel".equals(topology)) {
                Map<String, String> repl = util.infoSection("replication");
                if ("slave".equals(repl.get("role"))) {
                    record("redis.repl_lag", repl.get("master_last_io_seconds_ago"), now);
                } else {
                    record("redis.connected_slaves", repl.get("connected_slaves"), now);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static String kv(String info, String key) {
        for (String line : info.split("\\r?\\n")) {
            if (line.startsWith(key + ":")) {
                return line.substring(key.length() + 1).trim();
            }
        }
        return null;
    }

    private static long parseLong(String value) {
        try {
            return value == null ? 0 : Long.parseLong(value);
        } catch (Exception e) {
            return 0;
        }
    }

    private void record(String metric, String value, long timestamp) {
        if (metric == null || value == null || value.isEmpty()) {
            return;
        }
        try {
            double v = Double.parseDouble(value);
            metricsStore.record(metric, v, timestamp);
        } catch (NumberFormatException ignored) {
        }
    }
}
