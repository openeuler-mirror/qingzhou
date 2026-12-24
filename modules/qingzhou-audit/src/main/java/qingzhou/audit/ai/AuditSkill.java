package qingzhou.audit.ai;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.osgi.service.component.annotations.*;
import qingzhou.ai.SkillService;
import qingzhou.ai.ToolService;

/**
 * 「审计日志」技能：与控制台「审计日志」页同名，查询本实例的操作审计记录（登录与修改操作）。
 * 只读，且与 HTTP 接口共用 audit_roles 角色闸门（见 {@link AuditToolGuard}）。
 */
@Component(property = {
        SkillService.SKILL_NAME + "=审计日志",
        SkillService.SKILL_DESCRIPTION + "=当用户意图涉及查询操作审计记录、登录日志、追溯谁在何时做了什么操作、" +
                "安全审计与合规追溯、排查异常或失败操作、按操作人/操作/结果/关键字检索审计日志时激活本技能。" +
                "仅查询本实例已有的审计日志，只读，不修改任何资源。"})
public class AuditSkill implements SkillService {
    public static final String TOOL_LABEL = "AUDIT_LOG";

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

    @Override
    public String instruction() {
        return INSTRUCTION;
    }

    private static final String INSTRUCTION =
            "你正在使用「审计日志」技能，查询本实例的操作审计记录。审计日志只记录登录与修改类操作，数据量小、按天滚动留存。务必遵守：\n"
                    + "【数据来源与权限】只调用 AuditLogTool 读取已有审计记录，只读，不得修改任何资源。审计含操作人与来源地址等敏感信息，"
                    + "查看权限由 audit_roles 角色闸门控制（与审计日志页一致）；无权时工具会返回拒绝提示，如实告知用户无权查看，不要尝试绕过。\n"
                    + "【工具用法】AuditLogTool 参数：from/to 为时间范围（毫秒，缺省最近 1 天，最长可查天数见返回 maxDays，超限会报错）；"
                    + "actor 操作人、action 操作、result 结果（success/failure）精确筛选；keyword 不区分大小写匹配整行任意位置；"
                    + "page 页码（从 1 起）、size 每页条数（默认 20、最大 200）。返回 total 命中总数、truncated 是否因超限未读完整、items 当前页记录。\n"
                    + "【字段口径】items 每项：time 时间（毫秒）、actor 操作人、action 操作、targetType 目标类型、targetId 目标标识、"
                    + "result 结果（success 成功 / failure 失败）、clientIp 来源地址、traceId 追踪编号、detail 详情、device 操作设备（可能缺省）。\n"
                    + "【分页与汇总】分页返回，每次只返回一页：如实列出本页数据，禁止推测或编造其他页内容；用户问题涉及全部数据（统计/排序/找最值）时须说明结论仅基于本页。"
                    + "truncated=true 时如实说明结果不完整。跨页汇总须先经用户同意逐页读取，不得为补全而反复猜测调用。回复末尾注明“第 X 页/共约 N 条”，并提示可翻页。\n"
                    + "【呈现】结论先行、表格优先、证据可追溯：每条结论标注对应记录的时间、操作人、操作与结果；按时间从新到旧整理，"
                    + "异常/失败操作优先突出。不编造未返回的记录，不自行判定操作合规与否，只如实呈现审计事实。";
}