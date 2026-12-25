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
        ToolService.TOOL_NAME + "=" + AppListTool.NAME,
        ToolService.TOOL_DESCRIPTION + "=该接口一次性返回全部实例上登记的所有应用（不分页）。" +
                "每项包含 instanceId（所属实例）、appCode（应用编码，仅在同一实例内唯一）、name（名称）、info（描述）、" +
                "labels（标签，逗号分隔）、type（builtin 内置型 / detected 探测型）、" +
                "state（running 运行中 / notRunning 未运行 / notFound 未探测到程序）、detectedPath（安装路径）。" +
                "用途：全量应用盘点、按应用名称查出 appCode 及其所属实例。" +
                "统计类问题改用专用工具，数量由服务端算好，不要拉全量列表自行计数：" +
                "某 IP/实例上部署了几个应用用 " + InstanceAppsTool.NAME + "；某应用部署/运行在几个实例上用 " + AppDeploymentsTool.NAME + "。" +
                "注意：同一 appCode 可能出现在多个实例上，定位一个具体应用必须用 instanceId + appCode 组合，不能只凭 appCode。" +
                "按名称查 appCode/所属实例或做盘点计数时传 brief=true 省略描述/标签等冗余字段；需要应用完整信息时不传。",

        ToolService.PARAMETER_NAME + ".1=" + AppList.BRIEF,
        ToolService.PARAMETER_DESCRIPTION + ".1=true 时只返回 instanceId/appCode/name/state，省略 icon/描述/标签/类型/安装路径；名称→appCode 解析与盘点计数时传 true。",
        ToolService.PARAMETER_REQUIRED + ".1=false"})
public class AppListTool implements ToolService {
    static final String NAME = "AppListTool";
    @Reference
    private Json json;
    @Reference
    private AppList appList;

    @Override
    public String invoke(Map<String, Object> toolArgs) throws Exception {
        return json.toJson(appList.getFunction().apply(WebParameters.of(toolArgs)));
    }
}
