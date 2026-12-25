package qingzhou.audit.ai;

import java.util.Map;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.ai.ToolInterceptor;
import qingzhou.audit.AuditLogHandler;

/**
 * 审计工具的授权闸门：复用 {@link AuditLogHandler#isAllowed} 的 audit_roles 判定，
 * 与 HTTP 接口同一口径，避免 AI 通道绕过审计查看权限。由统一拦截器（ToolCallInterceptionService）在调用前执行。
 */
@Component(service = ToolInterceptor.class)
public class AuditToolGuard implements ToolInterceptor {
    @Reference
    private AuditLogHandler handler;

    @Override
    public String intercept(String toolName, Map<String, Object> argsMap, InterceptorContext context) {
        if (!AuditTool.TOOL_NAME.equals(toolName)) return null; // 不拦截其他工具
        return handler.isAllowed(context.getPrincipal(), context.getRoles())
                ? null
                : "查询失败：当前身份缺少审计日志查看权限（audit_roles），请联系管理员授权。";
    }
}