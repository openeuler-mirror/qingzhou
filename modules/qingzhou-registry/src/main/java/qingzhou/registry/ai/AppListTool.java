package qingzhou.registry.ai;

import java.util.Map;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.ai.ToolService;
import qingzhou.json.Json;
import qingzhou.registry.web.AppList;
import qingzhou.registry.web.WebParameters;

@Component(property = {
        ToolService.TOOL_LABEL + "=" + InvokeActionSkill.TOOL_LABEL,
        ToolService.TOOL_NAME + "=AppListTool",
        ToolService.TOOL_DESCRIPTION + "=该接口一次性返回全部实例上登记的所有应用（不分页），无需参数。" +
                "每项包含 instanceId（所属实例）、appCode（应用编码，仅在同一实例内唯一）、name（名称）、info（描述）、" +
                "labels（标签，逗号分隔）、type（builtin 内置型 / detected 探测型）、" +
                "state（running 运行中 / notRunning 未运行 / notFound 未探测到程序）、detectedPath（安装路径）。" +
                "用途：统计应用总数；统计某实例上部署了几个应用（按 instanceId 过滤，用户给的是 IP 时先用 InstanceTool 把 host 换算成 instanceId）；" +
                "统计某应用部署/运行在几个实例上（按 appCode 或 name 汇总不同的 instanceId，再结合 state 判断是否在运行）；" +
                "按应用名称查出 appCode 及其所属实例。" +
                "注意：同一 appCode 可能出现在多个实例上，定位一个具体应用必须用 instanceId + appCode 组合，不能只凭 appCode。"})
public class AppListTool implements ToolService {
    @Reference
    private Json json;
    @Reference
    private AppList appList;

    @Override
    public String invoke(Map<String, Object> toolArgs) throws Exception {
        return json.toJson(appList.getFunction().apply(WebParameters.of(toolArgs)));
    }
}
