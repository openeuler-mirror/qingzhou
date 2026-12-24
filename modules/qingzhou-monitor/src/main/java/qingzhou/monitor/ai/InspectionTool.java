package qingzhou.monitor.ai;

import java.util.*;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.ai.ToolService;
import qingzhou.json.Json;
import qingzhou.monitor.inspection.InspectionService;

/**
 * 系统巡检历史报告的只读出口：读取已判定落盘的历史记录，按时间/应用/模型/指标筛选后原样返回，
 * 不重算、不重判、不触发巡检。判定（level/rule/evidence/stale）随记录正文一并返回，供 AI 直接引用。
 */
@Component(property = {
        ToolService.TOOL_LABEL + "=" + InspectionSkill.TOOL_LABEL,
        ToolService.TOOL_NAME + "=InspectionTool",
        ToolService.TOOL_DESCRIPTION + "=读取平台周期性巡检的历史报告（已按巡检基线判定，含结论）。返回 records 为命中的报告头，" +
                "每项含 id 编号、at 生成时间、rangeFrom/rangeTo 覆盖时间范围、trigger 触发方式、level 总体状态、instances 覆盖实例数、" +
                "items 指标项数、critical/warn/stale 异常/关注/未采集数、rulesVersion 规则版本、source 来源位置、citationStatus 引用状态；" +
                "expanded=true 的报告另带 items 明细，每项含 title 名称、help 说明、labels 标签（app/model/instance/field/field_name）、" +
                "type 类型、first/last/min/max/avg 原值统计、level 判定（normal 正常/warn 关注/critical 异常）、rule 规则编号、evidence 原依据、stale 是否停止上报。" +
                "coverage 为命中报告的汇总统计。本工具只读，不重算、不重判、不触发巡检。",
        ToolService.PARAMETER_NAME + ".1=from",
        ToolService.PARAMETER_DESCRIPTION + ".1=时间范围起点（毫秒），按报告覆盖区间重叠筛选，缺省不限",
        ToolService.PARAMETER_REQUIRED + ".1=false",
        ToolService.PARAMETER_TYPE + ".1=integer",
        ToolService.PARAMETER_NAME + ".2=to",
        ToolService.PARAMETER_DESCRIPTION + ".2=时间范围终点（毫秒），缺省不限",
        ToolService.PARAMETER_REQUIRED + ".2=false",
        ToolService.PARAMETER_TYPE + ".2=integer",
        ToolService.PARAMETER_NAME + ".3=app",
        ToolService.PARAMETER_DESCRIPTION + ".3=按应用标签精确筛选指标项（不区分大小写），缺省不限",
        ToolService.PARAMETER_REQUIRED + ".3=false",
        ToolService.PARAMETER_TYPE + ".3=string",
        ToolService.PARAMETER_NAME + ".4=model",
        ToolService.PARAMETER_DESCRIPTION + ".4=按模型标签精确筛选指标项（不区分大小写），缺省不限",
        ToolService.PARAMETER_REQUIRED + ".4=false",
        ToolService.PARAMETER_TYPE + ".4=string",
        ToolService.PARAMETER_NAME + ".5=metric",
        ToolService.PARAMETER_DESCRIPTION + ".5=按指标名子串筛选指标项（不区分大小写），缺省不限",
        ToolService.PARAMETER_REQUIRED + ".5=false",
        ToolService.PARAMETER_TYPE + ".5=string",
        ToolService.PARAMETER_NAME + ".6=recordId",
        ToolService.PARAMETER_DESCRIPTION + ".6=指定单条报告编号，缺省返回全部命中报告",
        ToolService.PARAMETER_REQUIRED + ".6=false",
        ToolService.PARAMETER_TYPE + ".6=string",
        ToolService.PARAMETER_NAME + ".7=lang",
        ToolService.PARAMETER_DESCRIPTION + ".7=标题与说明语言，zh/en/zh_Hant，缺省 zh",
        ToolService.PARAMETER_REQUIRED + ".7=false",
        ToolService.PARAMETER_TYPE + ".7=string",
        ToolService.PARAMETER_NAME + ".8=limit",
        ToolService.PARAMETER_DESCRIPTION + ".8=展开正文的报告条数上限（最新优先），默认 20，最大 100；其余报告仅返回头部并标注“正文未展开”，可用 recordId 单独读取",
        ToolService.PARAMETER_REQUIRED + ".8=false",
        ToolService.PARAMETER_TYPE + ".8=integer"})
public class InspectionTool implements ToolService {
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;

    @Reference
    private Json json;
    @Reference
    private InspectionService service;

    @Override
    public String invoke(Map<String, Object> toolArgs) throws Exception {
        Map<String, Object> args = toolArgs == null ? new LinkedHashMap<>() : toolArgs;
        Long from = longArg(args.get("from"));
        Long to = longArg(args.get("to"));
        String app = text(args.get("app"));
        String model = text(args.get("model"));
        String metric = text(args.get("metric"));
        String recordId = text(args.get("recordId"));
        String lang = text(args.get("lang"));
        int limit = intArg(args.get("limit"));

        Map<String, Object> listed = service.listRecords();
        List<Map<String, Object>> heads = InspectionService.itemsOf(listed.get("records")); // 最新在前

        List<Map<String, Object>> matched = new ArrayList<>();
        for (Map<String, Object> head : heads) {
            if (recordId != null && !recordId.equals(text(head.get("id")))) continue;
            if (!overlaps(head, from, to)) continue;
            matched.add(head);
        }

        Set<String> apps = new LinkedHashSet<>();
        Set<String> models = new LinkedHashSet<>();
        Set<String> instances = new LinkedHashSet<>();
        List<Map<String, Object>> records = new ArrayList<>();
        int expanded = 0;
        long rangeFrom = Long.MAX_VALUE;
        long rangeTo = Long.MIN_VALUE;
        long totalItems = 0;
        long critical = 0;
        long warn = 0;
        long stale = 0;
        for (int i = 0; i < matched.size(); i++) {
            Map<String, Object> head = matched.get(i);
            totalItems += number(head.get("items"));
            critical += number(head.get("critical"));
            warn += number(head.get("warn"));
            stale += number(head.get("stale"));
            rangeFrom = Math.min(rangeFrom, number(head.get("rangeFrom")));
            rangeTo = Math.max(rangeTo, number(head.get("rangeTo")));

            Map<String, Object> entry = new LinkedHashMap<>(head);
            entry.put("source", source(head));
            // 只展开最新 limit 条正文，其余仅回头部，避免一次塞爆上下文
            Map<String, Object> detail = i < limit ? service.recordDetail(text(head.get("id")), lang) : null;
            if (detail == null) {
                entry.put("expanded", false);
                entry.put("citationStatus", i < limit ? "缺失/未读取" : "正文未展开");
            } else {
                List<Map<String, Object>> items = filterItems(InspectionService.itemsOf(detail.get("items")), app, model, metric);
                collectLabels(items, apps, models, instances);
                entry.put("items", items);
                entry.put("expanded", true);
                entry.put("citationStatus", "已读取");
                expanded++;
            }
            records.add(entry);
        }

        Map<String, Object> coverage = new LinkedHashMap<>();
        coverage.put("matchedRecords", matched.size());
        coverage.put("expandedRecords", expanded);
        coverage.put("totalItems", totalItems);
        coverage.put("critical", critical);
        coverage.put("warn", warn);
        coverage.put("stale", stale);
        Map<String, Object> timeRange = new LinkedHashMap<>();
        timeRange.put("from", matched.isEmpty() ? null : rangeFrom);
        timeRange.put("to", matched.isEmpty() ? null : rangeTo);
        coverage.put("timeRange", timeRange);
        coverage.put("apps", apps);
        coverage.put("models", models);
        coverage.put("instances", instances);

        Map<String, Object> filter = new LinkedHashMap<>();
        filter.put("from", from);
        filter.put("to", to);
        filter.put("app", app);
        filter.put("model", model);
        filter.put("metric", metric);
        filter.put("recordId", recordId);
        filter.put("lang", lang);
        filter.put("limit", limit);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("generatedAt", System.currentTimeMillis());
        body.put("filter", filter);
        body.put("settings", listed.get("settings"));
        body.put("intervalMillis", listed.get("intervalMillis"));
        body.put("retentionMillis", listed.get("retentionMillis"));
        body.put("rulesVersion", listed.get("rulesVersion"));
        body.put("coverage", coverage);
        body.put("records", records);
        return json.toJson(body);
    }

    /**
     * 报告覆盖区间与筛选窗口有重叠即命中；缺省窗口不限
     */
    private static boolean overlaps(Map<String, Object> head, Long from, Long to) {
        long at = number(head.get("at"));
        long rf = head.get("rangeFrom") == null ? at : number(head.get("rangeFrom"));
        long rt = head.get("rangeTo") == null ? at : number(head.get("rangeTo"));
        if (from != null && rt < from) return false;
        return to == null || rf <= to;
    }

    private static List<Map<String, Object>> filterItems(List<Map<String, Object>> items, String app, String model, String metric) {
        if (app == null && model == null && metric == null) return items;
        List<Map<String, Object>> kept = new ArrayList<>();
        for (Map<String, Object> item : items) {
            Map<?, ?> labels = item.get("labels") instanceof Map ? (Map<?, ?>) item.get("labels") : new LinkedHashMap<>();
            if (app != null && !app.equalsIgnoreCase(text(labels.get("app")))) continue;
            if (model != null && !model.equalsIgnoreCase(text(labels.get("model")))) continue;
            if (metric != null && !text(item.get("metricName")).toLowerCase(Locale.ROOT).contains(metric.toLowerCase(Locale.ROOT)))
                continue;
            kept.add(item);
        }
        return kept;
    }

    private static void collectLabels(List<Map<String, Object>> items, Set<String> apps, Set<String> models, Set<String> instances) {
        for (Map<String, Object> item : items) {
            if (!(item.get("labels") instanceof Map)) continue;
            Map<?, ?> labels = (Map<?, ?>) item.get("labels");
            addIfPresent(apps, labels.get("app"));
            addIfPresent(models, labels.get("model"));
            addIfPresent(instances, labels.get("instance"));
        }
    }

    private static void addIfPresent(Set<String> set, Object value) {
        String text = text(value);
        if (text != null && !text.isEmpty()) set.add(text);
    }

    // 来源位置复用巡检存储常量：store 名 + 正文键（BODY_PREFIX + id），不另写一份
    private static Map<String, Object> source(Map<String, Object> head) {
        String id = text(head.get("id"));
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("store", InspectionService.STORE_NAME);
        source.put("key", InspectionService.BODY_PREFIX + id);
        return source;
    }

    private static String text(Object value) {
        if (value == null) return null;
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static Long longArg(Object value) {
        if (value instanceof Number) return ((Number) value).longValue();
        String text = text(value);
        if (text == null) return null;
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int intArg(Object value) {
        Long parsed = longArg(value);
        if (parsed == null) return DEFAULT_LIMIT;
        return (int) Math.max(1, Math.min(MAX_LIMIT, parsed));
    }

    private static long number(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : 0;
    }
}