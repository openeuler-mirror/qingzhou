package qingzhou.registry.ai;

import java.util.*;

import qingzhou.registry.impl.AppStates;
import qingzhou.registry.web.AppInfo;

/**
 * 台账统计查询：仅供本包 AI 工具使用。数据来自 AssetLedger 的台账（纯内存），
 * 解析、匹配与计数在此完成，调用方只拿最终结果；数量由服务端算好，避免大模型对长列表计数出错。
 * 台账键名一律引用产生方常量；本类自产、仅供大模型消费的输出键无 Java 消费者，保持字面量。
 */
final class LedgerQueries {
    // 未命中时随错误返回的现有条目上限：够模型核对纠正即可，不得退化成全量列表
    private static final int MISS_SAMPLE_LIMIT = 5;

    private LedgerQueries() {
    }


    // 台账结构由 AssetLedger 固定：instances/apps 两个键，值均为 List<Map<String, Object>>
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> entries(Map<String, Object> ledger, String key) {
        return (List<Map<String, Object>>) ledger.get(key);
    }

    static Map<String, List<Map<String, Object>>> groupBy(List<Map<String, Object>> items, String key) {
        Map<String, List<Map<String, Object>>> grouped = new LinkedHashMap<>();
        for (Map<String, Object> item : items) {
            grouped.computeIfAbsent((String) item.get(key), k -> new ArrayList<>()).add(item);
        }
        return grouped;
    }

    // 未命中自纠样本：只取指定字段，最多 MISS_SAMPLE_LIMIT 条
    static List<Map<String, Object>> briefSamples(List<Map<String, Object>> items, String... keys) {
        List<Map<String, Object>> samples = new ArrayList<>();
        for (Map<String, Object> item : items) {
            if (samples.size() >= MISS_SAMPLE_LIMIT) break;
            Map<String, Object> brief = new HashMap<>();
            for (String key : keys) brief.put(key, item.get(key));
            samples.add(brief);
        }
        return samples;
    }

    static long countRunning(List<Map<String, Object>> apps) {
        return apps.stream().filter(app -> AppStates.RUNNING.equals(app.get(AppInfo.STATE))).count();
    }

    static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}