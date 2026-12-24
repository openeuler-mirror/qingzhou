package qingzhou.registry.ai;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.ai.ToolService;
import qingzhou.json.Json;
import qingzhou.registry.web.AssetLedgerHandler;
import qingzhou.registry.web.WebParameters;

import java.util.Map;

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
    private AssetLedgerHandler assetLedgerHandler;

    @Override
    public String invoke(Map<String, Object> toolArgs) throws Exception {
        WebParameters params = WebParameters.of(toolArgs);
        Object ledger = assetLedgerHandler.getFunction().apply(params);
        return json.toJson(LedgerQueries.appDeployments(ledger, params.getParameter(APP)));
    }
}