package qingzhou.app.rocketmq;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 独立进程内的快照采集器：一次 JVM 启动读取集群、主题、队列与消费组数据，按行输出供应用解析。
 * <p>
 * 直接调用 mqadmin 命令每查一项都要重启一个 JVM（本机实测约 3.5s），页面请求容易超时；
 * 该 helper 随应用 jar 发布，由 {@link RocketMqAdmin} 用安装目录 lib/* 作为运行时 classpath 拉起。
 * <p>
 * 这里全部通过反射调用 RocketMQ 客户端 API，不在编译期绑定某个版本：4.x 的响应类在
 * {@code org.apache.rocketmq.common.protocol.*}，5.x 迁到了 {@code org.apache.rocketmq.remoting.protocol.*}，
 * 方法名与 getter 不变但返回类型变了，按 4.x 编译的调用在 5.x 上会直接 NoSuchMethodError。
 * 反射按方法名 + 参数个数调用、按 getter 取值，因此同一个 helper 能在 4.x / 5.x 的 lib 下运行。
 */
public final class RocketMqSnapshot {
    private RocketMqSnapshot() {
    }

    public static void main(String[] args) throws Exception {
        Object admin = newAdmin(args.length > 0 ? args[0] : "127.0.0.1:9876");
        try {
            snapshot(admin);
        } finally {
            try {
                call(admin, "shutdown");
            } catch (Exception ignored) {
                // 关闭失败不影响已经输出的快照
            }
        }
    }

    private static Object newAdmin(String namesrv) throws Exception {
        Class<?> type = Class.forName("org.apache.rocketmq.tools.admin.DefaultMQAdminExt");
        Object admin = type.getConstructor(String.class).newInstance("qz-snapshot");
        call(admin, "setNamesrvAddr", namesrv);
        call(admin, "setInstanceName", "qz-snapshot-" + System.currentTimeMillis());
        call(admin, "start");
        return admin;
    }

    private static void snapshot(Object admin) throws Exception {
        Map<String, String> brokerAddrs = new HashMap<>();
        Object clusterInfo = call(admin, "examineBrokerClusterInfo");
        Map<?, ?> addrTable = asMap(call(clusterInfo, "getBrokerAddrTable"));
        if (addrTable != null) {
            for (Object brokerData : addrTable.values()) {
                String cluster = text(call(brokerData, "getCluster"));
                String brokerName = text(call(brokerData, "getBrokerName"));
                String address = text(call(brokerData, "selectBrokerAddr"));
                if (address.isEmpty()) continue;
                brokerAddrs.put(brokerName, address);

                Map<?, ?> addrs = asMap(call(brokerData, "getBrokerAddrs"));
                String brokerId = addrs == null || addrs.isEmpty()
                        ? "" : String.valueOf(addrs.keySet().iterator().next());

                StringBuilder line = new StringBuilder("CLUSTER\t")
                        .append(cluster).append('\t')
                        .append(brokerName).append('\t')
                        .append(brokerId).append('\t')
                        .append(address).append('\t');
                String version = "";
                String putTps = "0.00";
                String getTps = "0.00";
                String disk = "0";
                String uptime = "0";
                String waitMs = "0";
                try {
                    Map<?, ?> table = asMap(call(call(admin, "fetchBrokerRuntimeStats", address), "getTable"));
                    version = value(table, "brokerVersionDesc");
                    putTps = firstNumber(value(table, "putTps"));
                    getTps = firstNumber(value(table, "getTps"));
                    disk = percent(value(table, "commitLogDiskRatio"));
                    uptime = uptimeHours(value(table, "bootTimestamp"));
                    waitMs = value(table, "pageCacheLockTimeMills");
                } catch (Exception ignored) {
                    // 单个 Broker 运行时指标缺失不影响集群列表
                }
                line.append(version).append('\t').append(putTps).append('\t').append(getTps).append('\t')
                        .append(disk).append('\t').append(uptime).append('\t').append(waitMs);
                System.out.println(line);
            }
        }

        Set<String> topics = new LinkedHashSet<>();
        Object topicList = call(admin, "fetchAllTopicList");
        Object topicSet = call(topicList, "getTopicList");
        if (topicSet instanceof Set) {
            for (Object topic : (Set<?>) topicSet) {
                if (topic != null) topics.add(String.valueOf(topic));
            }
        }

        Set<String> groups = new HashSet<>();
        for (String topic : topics) {
            System.out.println("TOPIC\t" + topic);

            long messages = 0;
            String statsBroker = "";
            try {
                Object stats = call(admin, "examineTopicStats", topic);
                Map<?, ?> offsets = asMap(call(stats, "getOffsetTable"));
                if (offsets != null) {
                    for (Map.Entry<?, ?> entry : offsets.entrySet()) {
                        Object queue = entry.getKey();
                        Object offset = entry.getValue();
                        if (queue == null || offset == null) continue;
                        String brokerName = text(call(queue, "getBrokerName"));
                        if (statsBroker.isEmpty()) statsBroker = brokerName;
                        long min = lng(call(offset, "getMinOffset"));
                        long max = lng(call(offset, "getMaxOffset"));
                        long lastUpdate = lng(call(offset, "getLastUpdateTimestamp"));
                        messages += Math.max(0, max - min);
                        System.out.println("QUEUE\t" + topic + '\t' + brokerName + '\t' + text(call(queue, "getQueueId"))
                                + '\t' + min + '\t' + max + '\t' + (lastUpdate > 0 ? lastUpdate : ""));
                    }
                }
            } catch (Exception ignored) {
                // 主题可能刚创建或正在删除，队列数据留空
            }

            String address = brokerAddrs.get(statsBroker);
            if (address == null && !brokerAddrs.isEmpty()) address = brokerAddrs.values().iterator().next();

            double inTps = 0, outTps = 0;
            long in24 = 0, out24 = 0;
            if (address != null) {
                try {
                    Object put = call(admin, "viewBrokerStatsData", address, "TOPIC_PUT_NUMS", topic);
                    inTps += tps(put);
                    in24 += sum24Hour(put);
                } catch (Exception ignored) {
                    // 主题没有写入统计时按 0 处理
                }
            }

            Set<String> topicGroups = new LinkedHashSet<>();
            try {
                Object who = call(admin, "queryTopicConsumeByWho", topic);
                Object groupList = call(who, "getGroupList");
                if (groupList instanceof Set) {
                    for (Object group : (Set<?>) groupList) {
                        if (group == null) continue;
                        String name = String.valueOf(group);
                        topicGroups.add(name);
                        groups.add(name);
                    }
                }
            } catch (Exception ignored) {
                // 没有消费组时该调用会失败，按无消费组处理
            }
            if (address != null) {
                for (String group : topicGroups) {
                    try {
                        Object get = call(admin, "viewBrokerStatsData", address, "GROUP_GET_NUMS", topic + "@" + group);
                        outTps += tps(get);
                        out24 += sum24Hour(get);
                    } catch (Exception ignored) {
                        // 消费统计缺失时按 0 处理
                    }
                }
            }

            System.out.println("STAT\t" + topic + '\t' + String.join(",", topicGroups) + '\t' + messages + '\t'
                    + String.format(java.util.Locale.ROOT, "%.2f", inTps) + '\t'
                    + String.format(java.util.Locale.ROOT, "%.2f", outTps) + '\t' + in24 + '\t' + out24);
        }

        for (String address : brokerAddrs.values()) {
            try {
                Object wrapper = call(admin, "getAllSubscriptionGroup", address, 30000L);
                Map<?, ?> table = asMap(call(wrapper, "getSubscriptionGroupTable"));
                if (table == null) continue;
                for (Object group : table.keySet()) {
                    if (group != null) groups.add(String.valueOf(group));
                }
            } catch (Exception ignored) {
                // 订阅组读取失败不影响其他数据
            }
        }
        int businessGroups = 0;
        for (String group : groups) {
            if (!group.startsWith("%") && !group.startsWith("CID_")
                    && !group.startsWith("FILTERSRV_") && !group.startsWith("SELF_TEST_")
                    && !group.equals("TOOLS_CONSUMER") && !group.equals("DEFAULT_CONSUMER")) {
                businessGroups++;
            }
        }
        System.out.println("GROUPS\t" + businessGroups);
    }

    // ==================== 反射调用与取值 ====================

    /**
     * 按名称 + 参数个数调用方法。4.x/5.x 同名方法的返回类型不同，不能按返回类型匹配。
     */
    private static Object call(Object target, String name, Object... args) throws Exception {
        if (target == null) throw new IllegalArgumentException("target is null: " + name);
        Method matched = null;
        for (Method method : target.getClass().getMethods()) {
            if (!method.getName().equals(name) || method.getParameterCount() != args.length) continue;
            matched = method;
            break;
        }
        if (matched == null) throw new NoSuchMethodException(target.getClass().getName() + "." + name);
        try {
            return matched.invoke(target, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getTargetException();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new IllegalStateException(cause);
        }
    }

    private static Map<?, ?> asMap(Object value) {
        return value instanceof Map ? (Map<?, ?>) value : null;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static long lng(Object value) {
        if (value instanceof Number) return ((Number) value).longValue();
        try {
            return Long.parseLong(text(value));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /** 与 mqadmin statsAll 一致：优先日统计，其次小时、分钟。 */
    private static long sum24Hour(Object data) {
        long day = lng(safeCall(data, "getStatsDay", "getSum"));
        if (day != 0) return day;
        long hour = lng(safeCall(data, "getStatsHour", "getSum"));
        if (hour != 0) return hour;
        return lng(safeCall(data, "getStatsMinute", "getSum"));
    }

    private static double tps(Object data) {
        Object minute = safeCall(data, "getStatsMinute", "getTps");
        if (minute instanceof Number) return ((Number) minute).doubleValue();
        try {
            return Double.parseDouble(text(minute));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static Object safeCall(Object target, String first, String second) {
        try {
            return call(call(target, first), second);
        } catch (Exception e) {
            return null;
        }
    }

    private static String value(Map<?, ?> table, String key) {
        if (table == null) return "";
        Object value = table.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String firstNumber(String value) {
        String[] parts = value.split("\\s+");
        if (parts.length == 0 || parts[0].isEmpty()) return "0.00";
        try {
            return String.format(java.util.Locale.ROOT, "%.2f", Double.parseDouble(parts[0]));
        } catch (NumberFormatException e) {
            return "0.00";
        }
    }

    private static String percent(String ratio) {
        try {
            return String.format(java.util.Locale.ROOT, "%.2f", Double.parseDouble(ratio) * 100);
        } catch (NumberFormatException e) {
            return "0";
        }
    }

    private static String uptimeHours(String bootTimestamp) {
        try {
            long boot = Long.parseLong(bootTimestamp);
            return String.format(java.util.Locale.ROOT, "%.2f", (System.currentTimeMillis() - boot) / 3600000.0);
        } catch (NumberFormatException e) {
            return "0";
        }
    }
}
