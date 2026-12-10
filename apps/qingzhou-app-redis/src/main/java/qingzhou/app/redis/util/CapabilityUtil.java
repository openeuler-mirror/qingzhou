package qingzhou.app.redis.util;

import qingzhou.app.redis.RedisApp;

/**
 * 能力门控工具：按「部署形态 × Redis 版本」判断功能可用性。
 * 不可用时抛出带明确原因的异常，让用户知道「为什么不能用」。
 *
 * 形态：standalone / replication / sentinel / cluster
 * 版本门控基线：ACL=6.0、MEMORY USAGE=4.0、CLIENT KILL ID=6.0
 */
public final class CapabilityUtil {

    private CapabilityUtil() {}

    /** 当前实例连接，未切换时抛出明确提示。 */
    public static RedisUtil current() {
        RedisUtil util = RedisApp.getRedisUtil();
        if (util == null) {
            throw new IllegalStateException("请先切换到一个 Redis 实例");
        }
        return util;
    }

    public static String version() {
        return current().getRedisVersion();
    }

    public static boolean isCluster() {
        return current().isCluster();
    }

    public static boolean isSentinel() {
        return current().isSentinel();
    }

    public static boolean isReplica() {
        return "replica".equals(current().getRole());
    }

    public static boolean isSentinelNode() {
        return "sentinel".equals(current().getRole());
    }

    /** 版本要求：不满足抛异常。 */
    public static void requireVersion(String minVersion, String feature) {
        RedisUtil util = current();
        if (!util.isVersionAtLeast(minVersion)) {
            throw new IllegalStateException(
                    feature + " 需要 Redis " + minVersion + "+，当前版本 " + util.getRedisVersion());
        }
    }

    /** 非集群才放行：集群下需指定单个节点执行的能力。 */
    public static void requireNonCluster(String feature) {
        RedisUtil util = current();
        if (util.isCluster()) {
            throw new IllegalStateException(
                    feature + " 在集群模式下需指定单个节点执行，当前为集群形态");
        }
    }

    /** 仅集群放行。 */
    public static void requireCluster(String feature) {
        RedisUtil util = current();
        if (!util.isCluster()) {
            throw new IllegalStateException(
                    feature + " 仅集群模式支持，当前为 " + util.getMode() + " 形态");
        }
    }

    /** 哨兵节点本身无业务数据，拒绝数据类操作。 */
    public static void requireNonSentinel(String feature) {
        if (isSentinelNode()) {
            throw new IllegalStateException(
                    feature + " 不支持：当前为哨兵节点（redis-sentinel 无业务数据）");
        }
    }

    /** 主节点才放行（备份/恢复等需写主节点）。 */
    public static void requireMaster(String feature) {
        RedisUtil util = current();
        if (isReplica()) {
            throw new IllegalStateException(
                    feature + " 不支持：当前为从节点（只读），请切换到主节点执行");
        }
        if (isSentinelNode()) {
            throw new IllegalStateException(
                    feature + " 不支持：当前为哨兵节点（无业务数据）");
        }
    }

    /** ACL：Redis 6.0+ */
    public static void requireAcl(String feature) {
        requireVersion("6.0", feature + "（ACL）");
    }

    /** MEMORY USAGE：Redis 4.0+ */
    public static void requireMemoryUsage(String feature) {
        requireVersion("4.0", feature);
    }

    /** CLIENT KILL ID：Redis 6.0+ */
    public static void requireClientKillId(String feature) {
        requireVersion("6.0", feature);
    }
}
