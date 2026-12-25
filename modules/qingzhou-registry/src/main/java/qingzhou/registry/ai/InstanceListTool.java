package qingzhou.registry.ai;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.ai.ToolService;
import qingzhou.json.Json;
import qingzhou.registry.web.Instance;
import qingzhou.registry.web.WebParameters;

import java.util.Map;

@Component(property = {
        ToolService.TOOL_LABEL + "=" + InvokeActionSkill.TOOL_LABEL,
        ToolService.TOOL_NAME + "=" + InstanceListTool.NAME,
        ToolService.TOOL_DESCRIPTION + "=该接口一次性返回轻舟平台上全部实例（含离线实例）的列表。" +
                "每项包含 instanceId（实例 ID，本机实例固定为 -）、host（所在服务器的 IP 地址）、port（端口）、" +
                "online（是否在线）、local（是否本机）、appCount（该实例上登记的应用数量）、version（平台版本）、" +
                "os、cpuCores、totalMemoryBytes 等系统信息。" +
                "用途：统计实例数量、查询各实例的 IP 与在线状态；也是把用户口中的 IP/服务器换算成 instanceId 的入口——" +
                "执行任何应用相关操作前，先在本接口结果中按 host 匹配出 instanceId，再去限定应用。" +
                "只查某个实例上的应用清单与数量时，直接用 " + InstanceAppsTool.NAME + "（支持按 IP 查询），不必调用本接口。" +
                "统计实例数量、查 IP 与在线状态时传 brief=true 省略系统信息；需要 os/内存/版本等系统详情时不传。",

        ToolService.PARAMETER_NAME + ".1=" + Instance.BRIEF,
        ToolService.PARAMETER_DESCRIPTION + ".1=true 时只返回 instanceId/host/port/online/local/appCount，省略系统信息（os/内存/CPU/版本/JVM 等）；统计实例数、查 IP 与在线状态时传 true。",
        ToolService.PARAMETER_REQUIRED + ".1=false"})
public class InstanceListTool implements ToolService {
    static final String NAME = "InstanceListTool";
    @Reference
    private Json json;
    @Reference
    private Instance instance;

    @Override
    public String invoke(Map<String, Object> toolArgs) throws Exception {
        return json.toJson(instance.getFunction().apply(WebParameters.of(toolArgs)));
    }
}
