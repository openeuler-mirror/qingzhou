package qingzhou.http.server.auth.ai;

import java.util.Map;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.ai.ToolInterceptor;
import qingzhou.http.server.auth.AuthHandler;

/**
 * 在线用户工具的授权闸门：复用 {@link AuthHandler#isOnlineAllowed} 的 online_roles 判定，
 * 与 HTTP 接口同一口径，避免 AI 通道绕过在线用户查看权限。由统一拦截器（ToolCallInterceptionService）在调用前执行。
 */
@Component(service = ToolInterceptor.class)
public class OnlineSessionsGuard implements ToolInterceptor {
    @Reference
    private AuthHandler authHandler;

    @Override
    public String intercept(String toolName, Map<String, Object> argsMap, InterceptorContext context) {
        if (!OnlineSessionsTool.TOOL_NAME.equals(toolName)) return null; // 不拦截其他工具
        return authHandler.isOnlineAllowed(context.getPrincipal(), context.getRoles())
                ? null
                : "查询失败：当前身份缺少在线用户查看权限（online_roles），请联系管理员授权。";
    }
}