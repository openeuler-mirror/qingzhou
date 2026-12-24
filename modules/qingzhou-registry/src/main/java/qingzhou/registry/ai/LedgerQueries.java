package qingzhou.registry.ai;

import java.util.*;
import java.util.stream.Collectors;

import qingzhou.registry.impl.AppStates;
import qingzhou.registry.web.AppInfo;
import qingzhou.registry.web.AssetLedgerHandler;
import qingzhou.registry.web.Instance;
import qingzhou.registry.web.WebParameters;

/**
 * 台账统计查询：仅供本包 AI 工具使用。数据来自 AssetLedgerHandler 的台账（纯内存），
 * 解析、匹配与计数在此完成，调用方只拿最终结果；数量由服务端算好，避免大模型对长列表计数出错。
 * 台账键名一律引用产生方常量；本类自产、仅供大模型消费的输出键无 Java 消费者，保持字面量。
 */
final class LedgerQueries {
    // 未命中时随错误返回的现有条目上限：够模型核对纠正即可，不得退化成全量列表
    private static final int MISS_SAMPLE_LIMIT = 5;

    private LedgerQueries() {
    }

    // 按实例 ID 或 IP 查应用清单与数量。instanceId 比 IP 精确；
    // 同一 host 可能有多个实例（端口不同），按 IP 命中多个时全部返回，不取第一个
    static Map<String, Object> instanceApps(Object ledger, String instanceId, String ip) {
        instanceId = trimToNull(instanceId);
        ip = trimToNull(ip);
        Map<String, Object> result = new HashMap<>();
        if (instanceId == null && ip == null) {
            result.put("message", "请提供 instanceId 或 ip 参数。");
            return result;
        }

        List<Map<String, Object>> instances = entries(ledger, AssetLedgerHandler.INSTANCES);
        List<Map<String, Object>> apps = entries(ledger, AssetLedgerHandler.APPS);
        List<Map<String, Object>> matched = new ArrayList<>();
        for (Map<String, Object> instance : instances) {
            boolean hit = instanceId != null
                    ? instanceId.equals(instance.get(WebParameters.INSTANCE_ID))
                    : ip.equals(instance.get(Instance.HOST));
            if (hit) matched.add(instance);
        }
        result.put("matched", matched.size());
        if (matched.isEmpty()) {
            // 附部分现有实例供模型核对自纠，省一轮向用户反问；在线优先，上限防退化成全量列表
            List<Map<String, Object>> onlineFirst = new ArrayList<>(instances);
            onlineFirst.sort(Comparator.comparing(i -> !"true".equals(i.get(Instance.ONLINE))));
            result.put("existingInstances", briefSamples(onlineFirst, WebParameters.INSTANCE_ID, Instance.HOST, Instance.PORT, Instance.ONLINE));
            result.put("message", "未找到匹配的实例，请核对实例 ID 或 IP。existingInstances 为部分现有实例（非匹配结果），可据此纠正；完整列表调用 " + InstanceListTool.NAME + "。");
            return result;
        }
        if (matched.size() > 1) {
            result.put("message", "同一 IP 命中多个实例（端口不同），已全部返回，请分别说明。");
        }

        Map<String, List<Map<String, Object>>> appsByInstance = groupBy(apps, WebParameters.INSTANCE_ID);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> instance : matched) {
            List<Map<String, Object>> instanceApps = appsByInstance.getOrDefault(instance.get(WebParameters.INSTANCE_ID), Collections.emptyList());
            Map<String, Object> item = new HashMap<>();
            item.put(WebParameters.INSTANCE_ID, instance.get(WebParameters.INSTANCE_ID));
            item.put(Instance.HOST, instance.get(Instance.HOST));
            item.put(Instance.PORT, instance.get(Instance.PORT));
            item.put(Instance.ONLINE, instance.get(Instance.ONLINE));
            item.put("appCount", instanceApps.size());
            item.put("runningCount", countRunning(instanceApps));
            List<Map<String, Object>> briefApps = new ArrayList<>();
            for (Map<String, Object> app : instanceApps) {
                Map<String, Object> brief = new HashMap<>();
                brief.put(WebParameters.APP_CODE, app.get(WebParameters.APP_CODE));
                brief.put(AppInfo.NAME, app.get(AppInfo.NAME));
                brief.put(AppInfo.STATE, app.get(AppInfo.STATE));
                briefApps.add(brief);
            }
            item.put("apps", briefApps);
            items.add(item);
        }
        result.put("instances", items);
        return result;
    }

    // 按应用编码或名称汇总跨实例部署分布。appCode 精确匹配优先；
    // 名称匹配可能命中多个不同应用，全部返回候选交由用户确认，不静默取一。
    // instanceCount（部署数）与 runningCount（运行数）分开给出，避免把登记当成运行
    static Map<String, Object> appDeployments(Object ledger, String appKey) {
        String key = trimToNull(appKey);
        Map<String, Object> result = new HashMap<>();
        if (key == null) {
            result.put("message", "请提供 app 参数（应用编码或应用名称）。");
            return result;
        }

        List<Map<String, Object>> apps = entries(ledger, AssetLedgerHandler.APPS);
        List<Map<String, Object>> matched = apps.stream()
                .filter(app -> key.equals(app.get(WebParameters.APP_CODE))).collect(Collectors.toList());
        String matchType = WebParameters.APP_CODE;
        if (matched.isEmpty()) {
            matchType = "name";
            matched = apps.stream()
                    .filter(app -> key.equalsIgnoreCase((String) app.get(AppInfo.NAME))).collect(Collectors.toList());
            if (matched.isEmpty()) {
                String lowerKey = key.toLowerCase();
                matched = apps.stream()
                        .filter(app -> ((String) app.get(AppInfo.NAME)).toLowerCase().contains(lowerKey)).collect(Collectors.toList());
            }
        }
        result.put("matchType", matchType);
        if (matched.isEmpty()) {
            // 附部分现有应用供模型核对自纠；按 appCode 去重，同一应用多实例部署只列一次
            List<Map<String, Object>> distinctApps = new ArrayList<>();
            for (List<Map<String, Object>> group : groupBy(apps, WebParameters.APP_CODE).values()) {
                distinctApps.add(group.get(0));
            }
            result.put("candidateCount", 0);
            result.put("existingApps", briefSamples(distinctApps, WebParameters.APP_CODE, AppInfo.NAME));
            result.put("message", "未找到匹配的应用，请核对应用编码或名称。existingApps 为部分现有应用（非匹配结果），可据此纠正；完整列表调用 " + AppListTool.NAME + "。");
            return result;
        }

        Map<String, Map<String, Object>> instanceById = new HashMap<>();
        for (Map<String, Object> instance : entries(ledger, AssetLedgerHandler.INSTANCES)) {
            instanceById.put((String) instance.get(WebParameters.INSTANCE_ID), instance);
        }

        List<Map<String, Object>> candidates = new ArrayList<>();
        Map<String, List<Map<String, Object>>> byAppCode = groupBy(matched, WebParameters.APP_CODE);
        for (Map.Entry<String, List<Map<String, Object>>> entry : byAppCode.entrySet()) {
            List<Map<String, Object>> deployments = new ArrayList<>();
            for (Map<String, Object> app : entry.getValue()) {
                Map<String, Object> instance = instanceById.get(app.get(WebParameters.INSTANCE_ID));
                Map<String, Object> deployment = new HashMap<>();
                deployment.put(WebParameters.INSTANCE_ID, app.get(WebParameters.INSTANCE_ID));
                deployment.put(Instance.HOST, instance.get(Instance.HOST));
                deployment.put(Instance.PORT, instance.get(Instance.PORT));
                deployment.put(Instance.ONLINE, instance.get(Instance.ONLINE));
                deployment.put(AppInfo.STATE, app.get(AppInfo.STATE));
                deployment.put(AppInfo.DETECTED_PATH, app.get(AppInfo.DETECTED_PATH));
                deployments.add(deployment);
            }
            deployments.sort(Comparator.comparing(d -> String.valueOf(d.get(Instance.HOST))));

            Map<String, Object> candidate = new HashMap<>();
            candidate.put(WebParameters.APP_CODE, entry.getKey());
            candidate.put(AppInfo.NAME, entry.getValue().get(0).get(AppInfo.NAME));
            candidate.put("instanceCount", entry.getValue().size());
            candidate.put("runningCount", countRunning(entry.getValue()));
            candidate.put("deployments", deployments);
            candidates.add(candidate);
        }
        result.put("candidateCount", candidates.size());
        result.put("candidates", candidates);
        if (candidates.size() > 1) {
            result.put("message", "匹配到多个应用，请让用户确认是哪一个（按 appCode 区分），不要自行挑选。");
        }
        return result;
    }

    // 台账结构由 AssetLedgerHandler 固定：instances/apps 两个键，值均为 List<Map<String, Object>>
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> entries(Object ledger, String key) {
        return (List<Map<String, Object>>) ((Map<String, Object>) ledger).get(key);
    }

    private static Map<String, List<Map<String, Object>>> groupBy(List<Map<String, Object>> items, String key) {
        Map<String, List<Map<String, Object>>> grouped = new LinkedHashMap<>();
        for (Map<String, Object> item : items) {
            grouped.computeIfAbsent((String) item.get(key), k -> new ArrayList<>()).add(item);
        }
        return grouped;
    }

    // 未命中自纠样本：只取指定字段，最多 MISS_SAMPLE_LIMIT 条
    private static List<Map<String, Object>> briefSamples(List<Map<String, Object>> items, String... keys) {
        List<Map<String, Object>> samples = new ArrayList<>();
        for (Map<String, Object> item : items) {
            if (samples.size() >= MISS_SAMPLE_LIMIT) break;
            Map<String, Object> brief = new HashMap<>();
            for (String key : keys) brief.put(key, item.get(key));
            samples.add(brief);
        }
        return samples;
    }

    private static long countRunning(List<Map<String, Object>> apps) {
        return apps.stream().filter(app -> AppStates.RUNNING.equals(app.get(AppInfo.STATE))).count();
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}