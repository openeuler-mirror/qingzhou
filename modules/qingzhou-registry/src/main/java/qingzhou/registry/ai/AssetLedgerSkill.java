package qingzhou.registry.ai;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.osgi.service.component.annotations.*;
import qingzhou.ai.SkillService;
import qingzhou.ai.ToolService;

/**
 * 「资产台账」技能：与控制台「资产台账」页同名，回答平台的实例和应用部署情况。
 */
@Component(property = {
        SkillService.SKILL_NAME + "=资产台账",
        // 描述只供技能匹配器路由，详细口径放 instruction()，激活后才注入
        SkillService.SKILL_DESCRIPTION + "=轻舟平台资产台账全景盘点：一次返回全部实例（含离线）及其上登记的全部应用的完整清单，" +
                "含地址、在线状态、系统信息、应用标签、类型、运行状态、安装路径。适合整体盘点与清单导出；" +
                "单点数量统计或执行操作请用「" + InvokeActionSkill.NAME + "」技能。"})
public class AssetLedgerSkill implements SkillService {
    public static final String TOOL_LABEL = "ASSET_LEDGER";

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

    // 技能激活后注入系统提示词：台账用法与统计口径。字段清单在工具描述里，此处不重复
    @Override
    public String instruction() {
        return "【用法】全景盘点与清单导出类问题，调用一次 " + AssetLedgerTool.NAME
                + " 即得全部实例与全部应用，不要逐实例、逐应用多次查询。\n"
                + "【口径】应用归属于实例，appCode 仅在实例内唯一，统计某应用部署在几个实例须按 appCode 跨实例分组；"
                + "部署（登记）数不等于运行数，运行以 state=running 为准；实例离线时其上应用一律按未运行计。\n"
                + "【回答】基于同一次台账返回作答，注明数据口径（如是否含离线实例）；涉及数量时逐项核对后再给出。\n"
                // 示例强化“一次取全量”的行为，避免模型逐实例/逐应用多次查询
                + "【示例】\n"
                + "- “平台一共有多少实例和应用？”→ 调一次 " + AssetLedgerTool.NAME + "，按返回的 instances/apps 计数作答，并注明是否含离线实例。\n"
                + "- “导出全部应用清单”→ 同样只调一次 " + AssetLedgerTool.NAME + " 取全量，不要逐实例查询。\n"
                // 底线管“无数据时不造数”，与【口径】互补，不重复
                + "【底线】实例与应用的数量、地址、状态等必须取自台账返回；返回为空或调用失败时如实说明，不编造清单或凭常识补全。";
    }
}
