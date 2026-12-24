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

@Component(property = {
        SkillService.SKILL_NAME + "=执行操作",
        SkillService.SKILL_DESCRIPTION + "=该技能可查询轻舟平台的实例、应用、模型与业务数据，并读取实时监控状态。" +
                "平台层级为：实例（一台服务器，有唯一 instanceId 和 IP）→ 应用（归属于某个实例，appCode 仅在实例内唯一，同一应用可部署在多个实例上）→ 模型 → 业务数据。" +
                "执行任何操作都必须先限定实例，再确定应用和模型：用户给出 IP 时，先用 InstanceTool 把 IP（host）换算成 instanceId；" +
                "用户给出应用名称时，先用 AppListTool 查出 appCode 及其所属实例。" +
                "可回答：平台有几个实例、实例的 IP 是什么、某个 IP/实例上部署了几个应用、某个应用在几个实例上运行、" +
                "应用详情与模型详情、业务资源列表与详情，以及资源用量、系统健康、告警安全阈值等实时状态（monitor 动作）。" +
                "涉及跨实例的统计（如某应用共部署在几个实例）须汇总所有实例的数据后再回答，不得只看单个实例。"})
public class InvokeActionSkill implements SkillService {
    public static final String TOOL_LABEL = Constants.TOOL_LABEL_INVOKE_ACTION;

    private final Map<ToolService, Map<String, Object>> aiTools = new ConcurrentHashMap<>();

    @Reference(policy = ReferencePolicy.DYNAMIC, cardinality = ReferenceCardinality.MULTIPLE,
            target = "(" + ToolService.TOOL_LABEL + "=" + TOOL_LABEL + ")", // 按服务属性过滤
            unbind = "unbindAiTool")
    public void bindAiTool(ToolService tool, Map<String, Object> properties) {
        aiTools.put(tool, properties);
    }

    // OSGI 框架根据名称规则自动识别调用此方法或在子类的 @Reference 中指定
    public void unbindAiTool(ToolService tool) {
        aiTools.remove(tool);
    }

    @Override
    public Map<ToolService, Map<String, Object>> tools() {
        return Collections.unmodifiableMap(aiTools); // 只读视图：外部不得修改内部注册表
    }
}
