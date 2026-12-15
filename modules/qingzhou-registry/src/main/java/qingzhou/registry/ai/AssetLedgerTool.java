package qingzhou.registry.ai;

import java.util.Map;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.ai.ToolService;
import qingzhou.json.Json;
import qingzhou.registry.web.AssetLedgerHandler;
import qingzhou.registry.web.WebParameters;

@Component(property = {
        ToolService.TOOL_LABEL + "=" + AssetLedgerSkill.TOOL_LABEL,

        ToolService.TOOL_NAME + "=AssetLedgerTool",
        ToolService.TOOL_DESCRIPTION + "=该接口返回轻舟平台的资产台账。instances 是全部实例（含离线实例），" +
                "每项包含 instanceId（实例 ID，本实例固定为 -）、host、port、online（是否在线）、lastHeartbeatAt（上次心跳时间）、" +
                "version、os、cpuCores、totalMemoryBytes、appCount。apps 是这些实例上登记的全部应用，每项包含 instanceId（所在实例）、" +
                "appCode（应用编码）、name（应用名称）、labels（应用标签）、type（builtin 内置型 / detected 探测型）、" +
                "state（running 运行中 / notRunning 已探测到程序但没有运行 / notFound 已登记但没有探测到程序）、detectedPath（安装路径）。" +
                "实例离线时其上的应用一律为 notRunning。"})
public class AssetLedgerTool implements ToolService {
    @Reference
    private Json json;
    @Reference
    private AssetLedgerHandler assetLedgerHandler;

    @Override
    public String invoke(Map<String, Object> toolArgs) throws Exception {
        return json.toJson(assetLedgerHandler.getFunction().apply(WebParameters.of(toolArgs)));
    }
}
