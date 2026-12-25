package qingzhou.audit.ai;

import java.util.LinkedHashMap;
import java.util.Map;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.ai.ToolArgs;
import qingzhou.ai.ToolService;
import qingzhou.audit.AuditLogHandler;
import qingzhou.json.Json;

/**
 * 审计日志的只读出口：复用 {@link AuditLogHandler#query} 按时间范围与条件分页查询本实例审计记录，
 * 与 HTTP 接口同一查询口径与分页钳位。查看权限由 {@link AuditToolGuard} 按 audit_roles 拦截。
 */
@Component(property = {
        ToolService.TOOL_LABEL + "=" + AuditSkill.TOOL_LABEL,
        ToolService.TOOL_NAME + "=" + AuditTool.TOOL_NAME,
        ToolService.TOOL_DESCRIPTION + "=分页查询本实例的操作审计记录（登录与修改操作）。返回 total 命中总数、truncated 是否未读完整、"
                + "maxDays 最长可查天数、items 当前页记录。items 每项含 time 时间（毫秒）、actor 操作人、action 操作、targetType 目标类型、"
                + "targetId 目标标识、result 结果（success/failure）、clientIp 来源地址、traceId 追踪编号、detail 详情、device 操作设备（可能缺省）。"
                + "只读，不修改资源；查看权限受 audit_roles 控制。",
        ToolService.PARAMETER_NAME + ".1=from",
        ToolService.PARAMETER_DESCRIPTION + ".1=时间范围起点（毫秒），缺省为 to 往前 1 天；范围最长不超过 maxDays 天",
        ToolService.PARAMETER_REQUIRED + ".1=false",
        ToolService.PARAMETER_TYPE + ".1=integer",
        ToolService.PARAMETER_NAME + ".2=to",
        ToolService.PARAMETER_DESCRIPTION + ".2=时间范围终点（毫秒），缺省为当前时间",
        ToolService.PARAMETER_REQUIRED + ".2=false",
        ToolService.PARAMETER_TYPE + ".2=integer",
        ToolService.PARAMETER_NAME + ".3=actor",
        ToolService.PARAMETER_DESCRIPTION + ".3=按操作人精确筛选，缺省不限",
        ToolService.PARAMETER_REQUIRED + ".3=false",
        ToolService.PARAMETER_TYPE + ".3=string",
        ToolService.PARAMETER_NAME + ".4=action",
        ToolService.PARAMETER_DESCRIPTION + ".4=按操作精确筛选，缺省不限",
        ToolService.PARAMETER_REQUIRED + ".4=false",
        ToolService.PARAMETER_TYPE + ".4=string",
        ToolService.PARAMETER_NAME + ".5=result",
        ToolService.PARAMETER_DESCRIPTION + ".5=按结果筛选，success 或 failure，缺省不限",
        ToolService.PARAMETER_REQUIRED + ".5=false",
        ToolService.PARAMETER_TYPE + ".5=string",
        ToolService.PARAMETER_NAME + ".6=keyword",
        ToolService.PARAMETER_DESCRIPTION + ".6=关键字，不区分大小写匹配整行任意位置，缺省不限",
        ToolService.PARAMETER_REQUIRED + ".6=false",
        ToolService.PARAMETER_TYPE + ".6=string",
        ToolService.PARAMETER_NAME + ".7=page",
        ToolService.PARAMETER_DESCRIPTION + ".7=页码，从 1 起，缺省第 1 页",
        ToolService.PARAMETER_REQUIRED + ".7=false",
        ToolService.PARAMETER_TYPE + ".7=integer",
        ToolService.PARAMETER_NAME + ".8=size",
        ToolService.PARAMETER_DESCRIPTION + ".8=每页条数，默认 20，最大 200",
        ToolService.PARAMETER_REQUIRED + ".8=false",
        ToolService.PARAMETER_TYPE + ".8=integer"})
public class AuditTool implements ToolService {
    public static final String TOOL_NAME = "AuditLogTool";

    @Reference
    private Json json;
    @Reference
    private AuditLogHandler handler;

    @Override
    public String invoke(Map<String, Object> toolArgs) throws Exception {
        Map<String, Object> args = toolArgs == null ? new LinkedHashMap<>() : toolArgs;
        long to = ToolArgs.longArg(args.get("to"), System.currentTimeMillis());
        long from = ToolArgs.longArg(args.get("from"), to - AuditLogHandler.DAY_MILLIS);
        long page = ToolArgs.longArg(args.get("page"), 1);
        long size = ToolArgs.longArg(args.get("size"), AuditLogHandler.DEFAULT_PAGE_SIZE);
        try {
            Map<String, Object> data = handler.query(from, to, ToolArgs.text(args.get("actor")), ToolArgs.text(args.get("action")),
                    ToolArgs.text(args.get("result")), ToolArgs.text(args.get("keyword")), page, size);
            return json.toJson(data);
        } catch (IllegalArgumentException e) {
            return e.getMessage(); // 时间范围/分页非法：回友好提示，由 AI 转述给用户
        }
    }
}