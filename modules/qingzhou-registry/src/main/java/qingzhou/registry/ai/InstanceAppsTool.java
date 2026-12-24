package qingzhou.registry.ai;

import java.util.Map;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.ai.ToolService;
import qingzhou.json.Json;
import qingzhou.registry.web.AssetLedgerHandler;
import qingzhou.registry.web.WebParameters;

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
    private AssetLedgerHandler assetLedgerHandler;

    @Override
    public String invoke(Map<String, Object> toolArgs) throws Exception {
        WebParameters params = WebParameters.of(toolArgs);
        Object ledger = assetLedgerHandler.getFunction().apply(params);
        return json.toJson(LedgerQueries.instanceApps(ledger,
                params.getParameter(WebParameters.INSTANCE_ID), params.getParameter(IP)));
    }
}