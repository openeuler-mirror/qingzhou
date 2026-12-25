package qingzhou.registry.ai;

import java.util.Map;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.ai.ToolService;
import qingzhou.json.Json;
import qingzhou.registry.I18nService;
import qingzhou.registry.Registry;
import qingzhou.registry.web.*;

/**
 * 资产台账：把实例和应用整理成一份台账，供「资产台账」技能使用。
 * 控制台「资产台账」页不再请求后台，直接用应用列表和实例列表整理，所以这里不再提供页面接口。
 * 台账由 {@link AssetLedger} 统一产生，与部署分布 / 实例应用两个统计工具共用同一份数据。
 */
@Component(property = {
        ToolService.TOOL_LABEL + "=" + AssetLedgerSkill.TOOL_LABEL,

        ToolService.TOOL_NAME + "=" + AssetLedgerTool.NAME,
        ToolService.TOOL_DESCRIPTION + "=该接口返回轻舟平台的资产台账。instances 是全部实例（含离线实例），" +
                "每项包含 instanceId（实例 ID，本实例固定为 -）、host、port、online（是否在线）、lastHeartbeatAt（上次心跳时间）、" +
                "version、os、cpuCores、totalMemoryBytes、appCount。apps 是这些实例上登记的全部应用，每项包含 instanceId（所在实例）、" +
                "appCode（应用编码）、name（应用名称）、labels（应用标签）、type（builtin 内置型 / detected 探测型）、" +
                "state（running 运行中 / notRunning 已探测到程序但没有运行 / notFound 已登记但没有探测到程序）、detectedPath（安装路径）。" +
                "实例离线时其上的应用一律为 notRunning。"})
public class AssetLedgerTool implements ToolService {
    static final String NAME = "AssetLedgerTool";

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
        return json.toJson(AssetLedger.build(instance, appList, registry, i18nService, WebParameters.of(toolArgs)));
    }
}
