package qingzhou.app.rocketmq;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.apache.rocketmq.common.admin.TopicOffset;
import org.apache.rocketmq.common.admin.TopicStatsTable;
import org.apache.rocketmq.common.message.MessageQueue;
import org.apache.rocketmq.common.protocol.body.BrokerStatsData;
import org.apache.rocketmq.common.protocol.body.ClusterInfo;
import org.apache.rocketmq.common.protocol.body.GroupList;
import org.apache.rocketmq.common.protocol.body.KVTable;
import org.apache.rocketmq.common.protocol.body.SubscriptionGroupWrapper;
import org.apache.rocketmq.common.protocol.body.TopicList;
import org.apache.rocketmq.common.protocol.route.BrokerData;
import org.apache.rocketmq.tools.admin.DefaultMQAdminExt;

/**
 * 独立进程内的快照采集器：一次 JVM 启动读取集群、主题、队列与消费组数据，按行输出供应用解析。
 * <p>
 * 直接调用 mqadmin 命令每查一项都要重启一个 JVM（本机实测约 3.5s），页面请求容易超时；
 * 该 helper 随应用 jar 发布，由 {@link RocketMqAdmin} 用安装目录 lib/* 作为运行时 classpath 拉起。
 */
public final class RocketMqSnapshot {
    private RocketMqSnapshot() {
    }

    public static void main(String[] args) throws Exception {
        DefaultMQAdminExt admin = new DefaultMQAdminExt("qz-snapshot");
        admin.setNamesrvAddr(args[0]);
        admin.setInstanceName("qz-snapshot-" + System.currentTimeMillis());
        admin.start();
        try {
            snapshot(admin);
        } finally {
            admin.shutdown();
        }
    }

    private static void snapshot(DefaultMQAdminExt admin) throws Exception {
        ClusterInfo clusterInfo = admin.examineBrokerClusterInfo();
        Map<String, String> brokerAddrs = new HashMap<>();
        for (BrokerData brokerData : clusterInfo.getBrokerAddrTable().values()) {
            String address = brokerData.selectBrokerAddr();
            if (address == null) continue;
            brokerAddrs.put(brokerData.getBrokerName(), address);
            StringBuilder line = new StringBuilder("CLUSTER\t")
                    .append(brokerData.getCluster()).append('\t')
                    .append(brokerData.getBrokerName()).append('\t')
                    .append(brokerData.getBrokerAddrs().keySet().iterator().next()).append('\t')
                    .append(address).append('\t');
            String version = "";
            String putTps = "0.00";
            String getTps = "0.00";
            String disk = "0";
            String uptime = "0";
            String waitMs = "0";
            try {
                KVTable runtime = admin.fetchBrokerRuntimeStats(address);
                Map<String, String> table = runtime.getTable();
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

        TopicList topicList = admin.fetchAllTopicList();
        Set<String> groups = new HashSet<>();
        for (String topic : topicList.getTopicList()) {
            System.out.println("TOPIC\t" + topic);
            TopicStatsTable stats = null;
            try {
                stats = admin.examineTopicStats(topic);
            } catch (Exception ignored) {
                // 主题可能刚创建或正在删除，队列数据留空
            }
            double inTps = 0, outTps = 0;
            long in24 = 0, out24 = 0;
            long messages = 0;
            if (stats != null) {
                for (Map.Entry<MessageQueue, TopicOffset> entry : stats.getOffsetTable().entrySet()) {
                    MessageQueue queue = entry.getKey();
                    TopicOffset offset = entry.getValue();
                    long count = Math.max(0, offset.getMaxOffset() - offset.getMinOffset());
                    messages += count;
                    System.out.println("QUEUE\t" + topic + '\t' + queue.getBrokerName() + '\t' + queue.getQueueId()
                            + '\t' + offset.getMinOffset() + '\t' + offset.getMaxOffset()
                            + '\t' + (offset.getLastUpdateTimestamp() > 0 ? offset.getLastUpdateTimestamp() : ""));
                }
            }

            String address = brokerAddrs.get(topicBroker(stats));
            if (address == null && !brokerAddrs.isEmpty()) address = brokerAddrs.values().iterator().next();
            if (address != null) {
                try {
                    BrokerStatsData put = admin.viewBrokerStatsData(address, "TOPIC_PUT_NUMS", topic);
                    inTps += put.getStatsMinute().getTps();
                    in24 += sum24Hour(put);
                } catch (Exception ignored) {
                    // 主题没有写入统计时按 0 处理
                }
            }

            GroupList topicGroups;
            try {
                topicGroups = admin.queryTopicConsumeByWho(topic);
            } catch (Exception e) {
                topicGroups = null;
            }
            if (topicGroups != null) {
                for (String group : topicGroups.getGroupList()) {
                    groups.add(group);
                    if (address == null) continue;
                    try {
                        BrokerStatsData get = admin.viewBrokerStatsData(address, "GROUP_GET_NUMS", topic + "@" + group);
                        outTps += get.getStatsMinute().getTps();
                        out24 += sum24Hour(get);
                    } catch (Exception ignored) {
                        // 消费统计缺失时按 0 处理
                    }
                }
            }
            String groupNames = topicGroups == null ? "" : String.join(",", topicGroups.getGroupList());
            System.out.println("STAT\t" + topic + '\t' + groupNames + '\t' + messages + '\t'
                    + String.format(java.util.Locale.ROOT, "%.2f", inTps) + '\t'
                    + String.format(java.util.Locale.ROOT, "%.2f", outTps) + '\t' + in24 + '\t' + out24);
        }

        for (String address : brokerAddrs.values()) {
            try {
                SubscriptionGroupWrapper wrapper = admin.getAllSubscriptionGroup(address, 30000L);
                groups.addAll(wrapper.getSubscriptionGroupTable().keySet());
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

    /** 与 mqadmin statsAll 一致：优先日统计，其次小时、分钟。 */
    private static long sum24Hour(BrokerStatsData data) {
        if (data.getStatsDay() != null && data.getStatsDay().getSum() != 0) return data.getStatsDay().getSum();
        if (data.getStatsHour() != null && data.getStatsHour().getSum() != 0) return data.getStatsHour().getSum();
        return data.getStatsMinute() == null ? 0 : data.getStatsMinute().getSum();
    }

    private static String topicBroker(TopicStatsTable stats) {
        if (stats == null || stats.getOffsetTable().isEmpty()) return "";
        return stats.getOffsetTable().keySet().iterator().next().getBrokerName();
    }

    private static String value(Map<String, String> table, String key) {
        String value = table.get(key);
        return value == null ? "" : value.trim();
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
