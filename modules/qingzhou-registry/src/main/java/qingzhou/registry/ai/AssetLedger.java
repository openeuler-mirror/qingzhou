package qingzhou.registry.ai;

import java.util.*;

import qingzhou.registry.impl.AppStates;
import qingzhou.registry.web.*;

/**
 * 资产台账：产生与共享查询工具，仅供本包 AI 工具使用。
 * 实例清单取自 {@link Instance}、应用清单取自 {@link AppList}，与页面接口共用同一份数据函数，
 * 保证 AI 看到的和页面一致。「资产台账」工具原样返回它，部署分布与实例应用两个统计工具以它为查询底料，
 * 解析、匹配与计数用下方共享工具完成，数量由服务端算好，避免大模型对长列表计数出错。
 * <p>
 * 最新约定：离线实例不再保留应用，应用清单以 AppList 为准（本地与在线远端实例）。
 * <p>
 * 台账键名（instances/apps）由本类固定；工具自产、仅供大模型消费的输出键无 Java 消费者，保持字面量。
 */
final class AssetLedger {
    static final String INSTANCES = "instances";
    static final String APPS = "apps";
    // 未命中时随错误返回的现有条目上限：够模型核对纠正即可，不得退化成全量列表
    private static final int MISS_SAMPLE_LIMIT = 5;

    private AssetLedger() {
    }

    // ------------------------------------------------------------------ 产生

    static Map<String, Object> build(Instance instance, AppList appList, WebParameters params) {
        Map<String, Object> data = new HashMap<>();
        data.put(INSTANCES, instance.getFunction().apply(params));
        data.put(APPS, appList.getFunction().apply(params));
        return data;
    }

    // ------------------------------------------------------------------ 共享查询工具

    // 台账结构固定：instances/apps 两个键，值均为 List<Map<String, Object>>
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