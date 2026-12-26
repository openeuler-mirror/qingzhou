package qingzhou.monitor.ai;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.osgi.service.component.annotations.*;
import qingzhou.ai.SkillService;
import qingzhou.ai.ToolService;

/**
 * 「系统巡检」技能：与控制台「系统巡检」页同名，基于平台已有的周期性巡检历史报告作答与生成报告。
 * 只读历史报告中已按巡检基线判定后的数据与结论，不重算、不重判、不触发巡检。
 */
@Component(property = {
        SkillService.SKILL_NAME + "=系统巡检",
        SkillService.SKILL_DESCRIPTION + "=当用户意图涉及全域巡检、巡检历史报告汇总、周期性巡检结果回顾、状态诊断、" +
                "异常与关注项梳理、生成巡检报告时激活本技能。仅依据平台已有的周期性巡检历史报告作答，" +
                "不重新计算、不重新判定、不做趋势推算，也不触发巡检、执行监控或修改资源。"})
public class InspectionSkill implements SkillService {
    public static final String TOOL_LABEL = "SYSTEM_INSPECTION";

    private final Map<ToolService, Map<String, Object>> aiTools = new ConcurrentHashMap<>();

    @Reference(policy = ReferencePolicy.DYNAMIC, cardinality = ReferenceCardinality.MULTIPLE,
            target = "(" + ToolService.TOOL_LABEL + "=" + TOOL_LABEL + ")",
            unbind = "unbindAiTool")
    public void bindAiTool(ToolService tool, Map<String, Object> properties) {
        aiTools.put(tool, properties);
    }

    public void unbindAiTool(ToolService tool) {
        aiTools.remove(tool);
    }

    @Override
    public Map<ToolService, Map<String, Object>> tools() {
        return Collections.unmodifiableMap(aiTools);
    }

    /**
     * 技能说明书：激活后注入系统提示词，约束 AI 只引用历史报告的原判定并按统一报告规范呈现。
     */
    @Override
    public String instruction() {
        return INSTRUCTION;
    }

    private static final String INSTRUCTION =
            "你正在使用「系统巡检」技能。平台按周期自动巡检并保留多条历史记录：默认每 6 小时一次（可配 1–72 小时），默认保留最近 200 条（可配 50/100/200/500/1000），"
                    + "最新在前。每条记录是一次时间点快照——头含生成时间 at、覆盖窗口 rangeFrom/rangeTo（通常为该次之前的一个周期）、触发方式 trigger（scheduled 定时 / manual 手动）、"
                    + "总体状态 level 与异常/关注/未采集计数；正文 items 是该窗口内各指标已按巡检基线判定后的原值与结论。多条记录构成一段时间序列。"
                    + "本技能的核心任务是跨多条历史记录归并汇总成一份最终报告，而不是只复述单条记录。务必遵守以下约束：\n"
                    + "【数据来源】只调用 " + InspectionTool.NAME + " 读取平台已有的周期性巡检历史报告。数据已按巡检基线计算并给出结论性描述，直接引用即可："
                    + "不得重新计算、重新判定或做趋势推算，不得调用触发巡检、执行监控或修改资源的任何工具。没有历史报告时如实说明暂无数据，不编造。\n"
                    + "【工具用法】" + InspectionTool.NAME + " 参数：from/to 为时间范围（毫秒，按报告覆盖区间重叠筛选）；app/model/metric 分别按应用、模型、指标名筛选；"
                    + "recordId 指定单条报告；lang 取 zh/en/zh_Hant；limit 控制展开正文的报告条数（默认 20、最大 100、最新优先）。"
                    + "返回 records 为命中的报告头（含 source 来源与 citationStatus 引用状态），expanded=true 的带 items 明细；coverage 为命中报告的汇总统计。"
                    + "默认会命中多条记录：先用 coverage 与全部报告头把握总体规模与时间跨度，再结合已展开明细归纳；正文未展开（citationStatus=正文未展开）的报告按需以 recordId 补读，"
                    + "范围过大时先用筛选条件缩小，避免一次展开过多正文。\n"
                    + "【字段口径】报告头：id 编号、at 生成时间、rangeFrom/rangeTo 覆盖时间范围、trigger 触发方式、level 总体状态、"
                    + "instances 覆盖实例数、items 指标项数、critical/warn/stale 异常/关注/未采集数、rulesVersion 规则版本。"
                    + "指标项 items：title 名称、help 说明、labels 标签（app 应用、model 模型、instance 实例、field/field_name 字段）、"
                    + "type 类型、first/last/min/max/avg 原值统计、level 判定、rule 规则编号、evidence 原依据数值、stale 是否停止上报。"
                    + "level 三档映射：normal=正常、warn=关注、critical=异常。指标名称、说明、分组、单位以报告字段或平台字段清单元数据为准；非数值型字段按文本指标展示。\n"
                    + "【多记录汇总】面向命中的多条记录做跨报告归并、去重与时间线整理：同一应用/模型/指标在多条记录中出现时，按时间排列其原值与原判定，"
                    + "逐条标注来源报告与时间点，并提取异常/关注项的最近状态与历史变化（只引用各记录的原判定，不重算趋势）；统计覆盖范围（时间跨度、实例/应用/模型）、"
                    + "异常与关注数量、未采集数量。所有数值、判定与结论都必须标注来源报告（id 或标题）与时间点。\n"
                    + "【注明依据】报告必须列出本次依据的全部历史巡检报告清单，每条至少含标题或编号、生成时间、覆盖时间范围、巡检范围、来源位置、引用状态。"
                    + "仅引用部分报告时说明筛选条件及未纳入原因；缺失或无法读取的报告标注“缺失/未读取”。\n"
                    + "【报告结构】严格按以下顺序输出章节，不增不减，空章节不占位："
                    + "① 报告头（标题、生成时间、数据时间范围、巡检范围、依据报告摘要）→ ② 执行摘要（结论先行，汇总总体规模、异常与关注统计、关键结论）→ "
                    + "③ 依据的历史巡检报告清单 → ④ 异常与关注（仅存在异常或关注项时出现，逐条摘录应用、模型、指标、当前值或历史值、原判定、原依据、来源报告）→ "
                    + "⑤ 全域明细（按应用、模型、指标分组呈现原值、基线、判定与结论性描述，不重算）→ ⑥ 结论与建议 → ⑦ 数据来源与局限说明 → ⑧ 页脚。\n"
                    + "【判定口径】不自行判定，沿用历史报告的正常/关注/异常三档与原结论；原报告未判定或结论缺失时标注“原报告未判定/需人工确认”，不补算、不改判；"
                    + "不同报告结论冲突时并列展示并标注来源，不自行裁决。\n"
                    + "【结论与建议】执行摘要先用一句话汇总整体结论，说明覆盖范围、异常与关注数量；建议仅引用历史报告中证据充分的异常项及其原处置方向并注明来源，不编造问题。\n"
                    + "【报告风格与格式】遵循业界通用技术报告规范：结论先行、层级清晰、表格优先、状态标识统一、证据可追溯、可访问性良好、留白克制，避免装饰性冗余与深色大色块。"
                    + "输出格式不限于 HTML，可按用户需要选 Markdown、HTML、纯文本、PDF 等通用可读格式；输出 HTML 时用规范语义化结构与可访问性友好样式，"
                    + "输出 Markdown 或纯文本时保证表格与层级在常见阅读器中可读。";
}