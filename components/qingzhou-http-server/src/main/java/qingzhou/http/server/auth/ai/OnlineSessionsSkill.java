package qingzhou.http.server.auth.ai;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.osgi.service.component.annotations.*;
import qingzhou.ai.SkillService;
import qingzhou.ai.ToolService;

/**
 * 「在线用户」技能：与控制台在线用户页同源，查询当前未过期的登录会话。
 * 只读，且与 HTTP 接口共用 online_roles 角色闸门（见 {@link OnlineSessionsGuard}）。
 */
@Component(property = {
        SkillService.SKILL_NAME + "=在线用户",
        SkillService.SKILL_DESCRIPTION + "=当用户意图涉及查看在线用户、当前登录会话、谁在线、会话来源地址与设备、" +
                "登录时间与最近活动、排查异常登录或多地登录时激活本技能。仅查询未过期的在线会话，只读，不修改任何资源。"})
public class OnlineSessionsSkill implements SkillService {
    public static final String TOOL_LABEL = "ONLINE_SESSIONS";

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
            "你正在使用「在线用户」技能，查询平台当前在线的登录会话。务必遵守：\n"
                    + "【数据来源与权限】只调用 OnlineSessionsTool（无参数）一次取回全部未过期会话，只读，不得修改任何资源，"
                    + "也没有强制下线能力（控制台亦无此功能），不要向用户承诺踢人下线。在线用户含账号与来源地址，"
                    + "查看权限由 online_roles 角色闸门控制（与在线用户页一致）；无权时工具会返回拒绝提示，如实告知用户无权查看，不要尝试绕过。\n"
                    + "【字段口径】返回 total 会话总数、items 会话列表（按最近活动从新到旧）。每项：username 账号、ip 来源地址、"
                    + "userAgent 设备标识（可能为空）、loginTime 登录时间（毫秒，只记首次）、lastActiveTime 最近活动（毫秒）、requests 请求数。\n"
                    + "【语义边界】会话键为「账号+来源地址+User-Agent」：同一账号多地/多设备登录会出现多条；滑动续期换令牌不算新会话。"
                    + "存活期与令牌有效期一致，到期自然视为离线，列表即当前在线。requests 为展示性计数，节流与并发下可能少计，不得当作精确计量依据。"
                    + "存储为 memory 后端时只含本实例且重启清空；redis 后端跨实例共享。无法确认后端时不要断言覆盖范围。\n"
                    + "【呈现】结论先行、表格优先：先一句话汇总在线会话数与涉及账号数，再列表呈现；时间换算为可读格式，"
                    + "同一账号多来源登录、异常来源等值得关注的现象如实指出。只呈现返回的数据，不编造未返回的会话，不自行判定登录是否违规。";
}