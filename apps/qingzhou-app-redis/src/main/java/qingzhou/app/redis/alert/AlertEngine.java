package qingzhou.app.redis.alert;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import qingzhou.app.redis.RedisApp;
import qingzhou.json.Json;
import qingzhou.app.redis.store.AlertStore;
import qingzhou.app.redis.store.MetricsStore;
import qingzhou.app.redis.store.model.AlertRecord;
import qingzhou.app.redis.store.model.AlertRule;

public class AlertEngine implements Runnable {

    private static volatile AlertEngine instance;

    /** 同规则告警静默期：确认/恢复后 5 分钟内不重复触发，避免抖动重复通知。 */
    private static final long SILENCE_MS = 5 * 60 * 1000L;
    /** 告警升级阈值：未确认持续超过 30 分钟则从「警告」升级为「严重」并再次通知。 */
    private static final long ESCALATE_MS = 30 * 60 * 1000L;

    private final AlertStore alertStore;
    private final MetricsStore metricsStore;

    public AlertEngine(AlertStore alertStore, MetricsStore metricsStore) {
        this.alertStore = alertStore;
        this.metricsStore = metricsStore;
    }

    public static AlertEngine initialize(AlertStore alertStore, MetricsStore metricsStore) {
        instance = new AlertEngine(alertStore, metricsStore);
        return instance;
    }

    public static AlertEngine getInstance() {
        return instance;
    }

    @Override
    public void run() {

        if (RedisApp.getRedisUtil() == null) {
            return;
        }
        List<AlertRule> rules = alertStore.listRules();
        for (AlertRule rule : rules) {
            if (!rule.isEnabled()) {
                continue;
            }
            try {
                checkRule(rule);
            } catch (Exception ignored) {
            }
        }
    }

    private void checkRule(AlertRule rule) {
        Double latest = metricsStore.getLatest(rule.getMetric());
        if (latest == null) {
            return;
        }
        boolean triggered = compare(latest, rule.getThreshold(), rule.getComparator());
        AlertRecord lastRecord = latestRecord(rule.getId());
        long now = System.currentTimeMillis();

        if (!triggered) {
            // 指标已恢复正常：把尚未处理的告警标记为「已恢复」并通知恢复
            if (lastRecord != null && "未确认".equals(lastRecord.getStatus())) {
                alertStore.recoverRecord(lastRecord.getId());
                lastRecord.setStatus("已恢复");
                notifyWebhook(rule, lastRecord);
            }
            return;
        }

        if (lastRecord != null) {
            if ("未确认".equals(lastRecord.getStatus())) {
                // 升级：未确认持续超阈值且尚非严重级，升级为严重并再次通知
                if (now - lastRecord.getTriggeredAt() >= ESCALATE_MS && !"严重".equals(lastRecord.getLevel())) {
                    AlertRecord escalated = new AlertRecord();
                    escalated.setRuleId(rule.getId());
                    escalated.setRuleName(rule.getName() + "（升级）");
                    escalated.setValue(latest);
                    escalated.setThreshold(rule.getThreshold());
                    escalated.setLevel("严重");
                    escalated.setStatus("未确认");
                    escalated.setTriggeredAt(now);
                    alertStore.addRecord(escalated);
                    notifyWebhook(rule, escalated);
                }
                // 已有未确认记录：静默，不重复建记录
                return;
            }
            // 已确认/已恢复后进入静默期，避免告警抖动
            if (now - lastRecord.getTriggeredAt() < SILENCE_MS) {
                return;
            }
        }

        AlertRecord record = new AlertRecord();
        record.setRuleId(rule.getId());
        record.setRuleName(rule.getName());
        record.setValue(latest);
        record.setThreshold(rule.getThreshold());
        record.setLevel(rule.getLevel());
        record.setStatus("未确认");
        record.setTriggeredAt(now);
        alertStore.addRecord(record);
        notifyWebhook(rule, record);
    }

    private AlertRecord latestRecord(String ruleId) {
        AlertRecord latest = null;
        for (AlertRecord record : alertStore.getRecords()) {
            if (!ruleId.equals(record.getRuleId())) {
                continue;
            }
            if (latest == null || record.getTriggeredAt() > latest.getTriggeredAt()) {
                latest = record;
            }
        }
        return latest;
    }

    private void notifyWebhook(AlertRule rule, AlertRecord record) {
        String target = rule.getWebhookUrl();
        if (target == null || target.trim().isEmpty()) {
            return;
        }
        final String url = target.trim();
        Thread thread = new Thread(() -> postWebhook(url, buildPayload(rule, record)), "redis-alert-webhook");
        thread.setDaemon(true);
        thread.start();
    }

    private Map<String, Object> buildPayload(AlertRule rule, AlertRecord record) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ruleName", record.getRuleName());
        payload.put("metric", rule.getMetric());
        payload.put("level", record.getLevel());
        payload.put("value", record.getValue());
        payload.put("threshold", record.getThreshold());
        payload.put("status", record.getStatus());
        payload.put("triggeredAt", record.getTriggeredAt());
        payload.put("instance", RedisApp.getCurrentInstanceName());
        return payload;
    }

    private void postWebhook(String url, Map<String, Object> payload) {
        try {
            Json json = RedisApp.getAppContext().getService(Json.class);
            String body = json != null ? json.toJson(payload) : payload.toString();
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            conn.getResponseCode();
            conn.disconnect();
        } catch (Exception ignored) {
        }
    }

    private boolean compare(double value, double threshold, String comparator) {
        if (comparator == null) {
            return false;
        }
        switch (comparator.trim()) {
            case ">":
                return value > threshold;
            case ">=":
                return value >= threshold;
            case "<":
                return value < threshold;
            case "<=":
                return value <= threshold;
            case "=":
            case "==":
                return Double.compare(value, threshold) == 0;
            case "!=":
                return Double.compare(value, threshold) != 0;
            default:
                return false;
        }
    }
}
