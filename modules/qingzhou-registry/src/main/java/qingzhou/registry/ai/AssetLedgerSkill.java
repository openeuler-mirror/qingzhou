package qingzhou.registry.ai;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.component.annotations.ReferenceCardinality;
import org.osgi.service.component.annotations.ReferencePolicy;
import qingzhou.ai.Constants;
import qingzhou.ai.SkillService;
import qingzhou.ai.ToolService;

/**
 * 「资产台账」技能：与控制台「资产台账」页同名，回答平台的实例和应用部署情况。
 * 页面接口与技能工具取同一份数据，见 {@link qingzhou.registry.web.LedgerHandler}。
 */
@Component(property = {
        SkillService.SKILL_NAME + "=资产台账",
        SkillService.SKILL_DESCRIPTION + "=该技能可查询轻舟平台的资产台账：全部轻舟实例（含离线实例）及其上登记的全部应用，" +
                "包括实例地址、在线状态、系统信息，以及应用的名称、编码、标签、类型、运行状态和安装路径。" +
                "当用户想了解有哪些实例和应用、应用在哪些实例上运行或未运行、哪些应用已部署但没有探测到程序时，使用本技能。"})
public class AssetLedgerSkill implements SkillService {
    public static final String TOOL_LABEL = Constants.TOOL_LABEL_ASSET_LEDGER;

    private final Map<ToolService, Map<String, Object>> aiTools = new ConcurrentHashMap<>();

    @Reference(policy = ReferencePolicy.DYNAMIC, cardinality = ReferenceCardinality.MULTIPLE,
            target = "(" + ToolService.TOOL_LABEL + "=" + TOOL_LABEL + ")", // 按服务属性过滤
            unbind = "unbindAiTool")
    public void bindAiTool(ToolService tool, Map<String, Object> properties) {
        aiTools.put(tool, properties);
    }

    public void unbindAiTool(ToolService tool) {
        aiTools.remove(tool);
    }

    @Override
    public Map<ToolService, Map<String, Object>> tools() {
        return Collections.unmodifiableMap(aiTools); // 只读视图：外部不得修改内部注册表
    }
}
