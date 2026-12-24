package qingzhou.http.server.auth.ai;

import java.util.Map;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.ai.ToolService;
import qingzhou.http.server.auth.AuthHandler;
import qingzhou.json.Json;

/**
 * 在线用户的只读出口：复用 {@link AuthHandler#onlineSessions()}，与 HTTP 接口同一数据与排序。
 * 查看权限由 {@link OnlineSessionsGuard} 按 online_roles 拦截。
 */
@Component(property = {
        ToolService.TOOL_LABEL + "=" + OnlineSessionsSkill.TOOL_LABEL,
        ToolService.TOOL_NAME + "=" + OnlineSessionsTool.TOOL_NAME,
        ToolService.TOOL_DESCRIPTION + "=查询当前未过期的在线登录会话（无参数，一次返回全部）。返回 total 会话总数、items 会话列表"
                + "（按最近活动从新到旧），每项含 username 账号、ip 来源地址、userAgent 设备标识、loginTime 登录时间（毫秒）、"
                + "lastActiveTime 最近活动（毫秒）、requests 请求数（展示性计数，可能少计）。只读，不修改资源；查看权限受 online_roles 控制。"})
public class OnlineSessionsTool implements ToolService {
    public static final String TOOL_NAME = "OnlineSessionsTool";

    @Reference
    private Json json;
    @Reference
    private AuthHandler authHandler;

    @Override
    public String invoke(Map<String, Object> toolArgs) throws Exception {
        return json.toJson(authHandler.onlineSessions());
    }
}