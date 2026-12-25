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
        SkillService.SKILL_NAME + "=" + InvokeActionSkill.NAME,
        // 描述只供技能匹配器路由（每次提问都会连同全部技能描述送入一次匹配调用，且按长度挤占对话历史预算），
        // 详细操作手册放 instruction()，激活后才注入
        SkillService.SKILL_DESCRIPTION + "=查询与操作轻舟平台的实例、应用、模型和业务数据：实例列表与 IP、某实例/IP 上的应用数量、" +
                "某应用的跨实例部署分布、应用与模型详情、业务数据列表/详情/新建、实时监控（资源用量、系统健康、告警阈值）。"})
public class InvokeActionSkill implements SkillService {
    static final String NAME = "执行操作";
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

    // 技能激活后注入系统提示词的操作手册：层级与铁律、问题到工具的路由、统计口径。
    // 分页规则等单工具细节写在各工具描述里，此处不重复
    @Override
    public String instruction() {
        return "【平台层级】实例（一台服务器，有唯一 instanceId 和 IP，本机实例 ID 固定为 -）→ 应用（归属于某个实例，"
                + "appCode 仅在实例内唯一，同一应用可部署在多个实例上）→ 模型 → 业务数据。\n"
                + "【铁律】执行任何操作必须先限定实例，再确定应用和模型：用户给出 IP 时，先用 " + InstanceListTool.NAME
                + " 把 IP（host）换算成 instanceId（传 brief=true）；给出应用名称时，先用 " + AppListTool.NAME
                + " 查出 appCode 及其所属实例（传 brief=true）；存在多个候选实例或应用时，先向用户确认，不得擅自挑选。\n"
                + "【问题→工具】\n"
                + "- 实例总数、各实例 IP 与在线状态：" + InstanceListTool.NAME + "（传 brief=true 省略系统信息）\n"
                + "- 某 IP/实例上部署了几个应用、哪些在运行：" + InstanceAppsTool.NAME + "（可直接传 IP）\n"
                + "- 某应用部署/运行在几个实例、都在哪些 IP：" + AppDeploymentsTool.NAME + "（可传编码或名称）\n"
                + "- 应用详情与模型清单：" + AppInfoTool.NAME + "（只要模型清单时传 brief=true）；模型字段与动作规则：" + AppModelTool.NAME
                + "；只判断模型是否有某动作：" + IfActionExistsTool.NAME + "\n"
                + "- 业务数据列表：" + ActionsToolRegistry.TOOL_NAME_PREFIX + qingzhou.registry.Constants.ACTION_CODE_PAGE
                + "；详情：" + ActionsToolRegistry.TOOL_NAME_PREFIX + qingzhou.registry.Constants.ACTION_CODE_SHOW
                + "；实时状态/监控：" + ActionsToolRegistry.TOOL_NAME_PREFIX + qingzhou.registry.Constants.ACTION_CODE_MONITOR
                + "；新建：" + ActionsToolRegistry.TOOL_NAME_PREFIX + qingzhou.registry.Constants.ACTION_CODE_ADD + "\n"
                + "【口径】部署（登记）数不等于运行数；state：running 运行中 / notRunning 未运行 / notFound 未探测到程序；"
                + "实例离线时其上应用一律按未运行计。数量统计以工具返回的服务端计数为准，不要自行对列表计数。\n"
                + "【监控】查看多个实例或多个应用的监控状态时，按实例逐个调用 monitor 后汇总，并注明各结果所属的实例（IP）。\n"
                // 示例演示路由表传达不了的多步解析顺序、多候选确认与追问延续，不重复路由表本身
                + "【示例】\n"
                + "- “192.168.1.10 上部署了几个应用？”→ " + InstanceAppsTool.NAME + "(ip=\"192.168.1.10\")，直接采用返回的应用计数，无需先查实例列表。\n"
                + "- “订单应用运行在几个实例？”→ " + AppDeploymentsTool.NAME + "(app=\"订单\")，按返回的部署数/运行数作答；名称命中多个候选时先列候选请用户确认，不擅自挑选。\n"
                + "- “第 2 页”（紧接上轮数据列表的追问）→ 沿用上一轮已限定的实例与应用，调业务数据列表动作工具并传 page=2，不要重新解析实例或改用别的技能。\n"
                + "- “新建一条业务数据”→ 先按铁律限定实例与应用（缺失则先问用户），再调新建动作工具。\n"
                // 底线管“无数据时不造数”，与【口径】的“怎么计数”互补，不重复
                + "【底线】实例数、IP、应用清单、运行状态、监控数值等一切事实必须来自工具返回；工具未调用、调用失败或返回为空时，"
                + "如实说明“未获取到/调用失败”，禁止编造或凭常识补全；分页结论仅基于已返回页，不臆测其他页。";
    }
}
