package qingzhou.registry.ai;

import java.util.*;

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

        ToolService.TOOL_NAME + "=" + InstanceAppsTool.NAME,
        ToolService.TOOL_DESCRIPTION + "=该接口按实例查询应用清单与数量，instanceId 与 ip 二选一（同时提供时以 instanceId 为准），" +
                "服务端完成 IP 到实例的解析与计数。返回 matched（命中实例数）与 instances 数组，" +
                "每项含 instanceId、host、port、online、appCount（应用总数）、runningCount（运行中数量）、" +
                "apps（精简清单：appCode、name、state）。" +
                "回答“某 IP/某实例上部署了几个应用”“哪些在运行”直接用本接口，不必先调 " + InstanceListTool.NAME + " 再调 " + AppListTool.NAME + "。" +
                "同一台服务器可能运行多个实例（IP 相同、端口不同），命中多个时全部返回，须分别说明；" +
                "未命中时按返回的 message 提示用户核对。",

        ToolService.PARAMETER_NAME + ".1=" + WebParameters.INSTANCE_ID,
        ToolService.PARAMETER_DESCRIPTION + ".1=轻舟实例的 ID（本机实例固定为 -）。与 ip 二选一，同时提供时以本参数为准。",
        ToolService.PARAMETER_REQUIRED + ".1=false",

        ToolService.PARAMETER_NAME + ".2=" + InstanceAppsTool.IP,
        ToolService.PARAMETER_DESCRIPTION + ".2=实例所在服务器的 IP 地址，与实例列表中的 host 匹配。与 instanceId 二选一；同一 IP 上有多个实例时全部返回。",
        ToolService.PARAMETER_REQUIRED + ".2=false"})
public class InstanceAppsTool implements ToolService {
    static final String NAME = "InstanceAppsTool";
    static final String IP = "ip"; // 仅本工具的 AI 入参，非 web 请求参数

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
        return json.toJson(instanceApps(ledger,
                params.getParameter(WebParameters.INSTANCE_ID), params.getParameter(IP)));
    }

    // 按实例 ID 或 IP 查应用清单与数量。instanceId 比 IP 精确；
    // 同一 host 可能有多个实例（端口不同），按 IP 命中多个时全部返回，不取第一个
    private Map<String, Object> instanceApps(Map<String, Object> ledger, String instanceId, String ip) {
        instanceId = trimToNull(instanceId);
        ip = trimToNull(ip);
        Map<String, Object> result = new HashMap<>();
        if (instanceId == null && ip == null) {
            result.put("message", "请提供 instanceId 或 ip 参数。");
            return result;
        }

        List<Map<String, Object>> instances = entries(ledger, AssetLedger.INSTANCES);
        List<Map<String, Object>> apps = entries(ledger, AssetLedger.APPS);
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
}