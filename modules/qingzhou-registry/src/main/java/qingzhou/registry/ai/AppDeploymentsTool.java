package qingzhou.registry.ai;

import java.util.*;
import java.util.stream.Collectors;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.ai.ToolService;
import qingzhou.json.Json;
import qingzhou.registry.I18nService;
import qingzhou.registry.Registry;
import qingzhou.registry.web.*;

import static qingzhou.registry.ai.LedgerQueries.*;

@Component(property = {
        ToolService.TOOL_LABEL + "=" + InvokeActionSkill.TOOL_LABEL,

        ToolService.TOOL_NAME + "=" + AppDeploymentsTool.NAME,
        ToolService.TOOL_DESCRIPTION + "=该接口查询某个应用在全平台的部署分布，app 传应用编码（appCode）或应用名称：" +
                "优先按 appCode 精确匹配，匹配不到再按名称匹配（忽略大小写，支持部分名称）。" +
                "服务端跨全部实例（含离线实例）汇总，返回 candidates 数组，每项含 appCode、name、" +
                "instanceCount（部署实例数）、runningCount（运行中实例数）、" +
                "deployments（逐实例明细：instanceId、host、port、online、state、detectedPath）。" +
                "回答“某应用部署/运行在几个实例上”“某应用都在哪些 IP 上”直接用本接口，不要拉全量应用列表自行统计。" +
                "注意：instanceCount 是部署（登记）数，runningCount 才是运行数，不可混用；实例离线时其上应用一律按未运行计。" +
                "名称匹配到多个应用时全部返回候选，须让用户确认，不得擅自挑选。",

        ToolService.PARAMETER_NAME + ".1=" + AppDeploymentsTool.APP,
        ToolService.PARAMETER_DESCRIPTION + ".1=应用编码（appCode）或应用名称，优先按编码精确匹配，名称匹配忽略大小写、支持部分名称。",
        ToolService.PARAMETER_REQUIRED + ".1=true"})
public class AppDeploymentsTool implements ToolService {
    static final String NAME = "AppDeploymentsTool";
    static final String APP = "app"; // 仅本工具的 AI 入参（编码或名称），非 web 请求参数

    @Reference
    private Json json;
    @Reference
    private Registry registry;
    @Reference
    private I18nService i18nService;
    @Reference
    private Instance instance;
    @Reference
    private AppList appList;

    @Override
    public String invoke(Map<String, Object> toolArgs) throws Exception {
        WebParameters params = WebParameters.of(toolArgs);
        Map<String, Object> ledger = AssetLedger.build(instance, appList, registry, i18nService, params);
        return json.toJson(appDeployments(ledger, params.getParameter(APP)));
    }

    // 按应用编码或名称汇总跨实例部署分布。appCode 精确匹配优先；
    // 名称匹配可能命中多个不同应用，全部返回候选交由用户确认，不静默取一。
    // instanceCount（部署数）与 runningCount（运行数）分开给出，避免把登记当成运行
    private Map<String, Object> appDeployments(Map<String, Object> ledger, String appKey) {
        String key = LedgerQueries.trimToNull(appKey);
        Map<String, Object> result = new HashMap<>();
        if (key == null) {
            result.put("message", "请提供 app 参数（应用编码或应用名称）。");
            return result;
        }

        List<Map<String, Object>> apps = entries(ledger, AssetLedger.APPS);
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
        for (Map<String, Object> instance : entries(ledger, AssetLedger.INSTANCES)) {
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
}