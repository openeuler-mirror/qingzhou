package qingzhou.agent;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.registry.AgentDomainService;
import qingzhou.shell.ShellResult;
import qingzhou.shell.ShellService;

/**
 * WebShell 端点：执行内建目录命令或中心下发的自定义命令。
 * 信任模型：中心对 agent 是完全可信方（经 invoke 本就可执行应用安装/部署类动作），
 * 因此 {@link ShellService} 的危险命令校验是尽力而为的纵深防御（防误用与常见危险形态），
 * 不是安全边界——黑名单无法抵御刻意绕过（如解释器变体）。「只读」保证仅对内建目录
 * 与中心管理员配置的命令目录成立，不约束被攻陷的中心。
 * 信封加密、AAD 绑定与防重放由基座承担，与 invoke/metrics 同一攻击面。
 */
@Component(property = {
        HttpHandler.HANDLE_PATH + "=" + ShellService.REMOTE_SHELL_URI,
        HttpHandler.HANDLE_NO_AUTH + "=true",
        HttpHandler.HANDLE_METHODS + "=POST"},
        service = HttpHandler.class)
public class Shell extends AbstractAgentHandler {
    @Reference
    private Json json;
    @Reference
    private ShellService shellService;

    @Reference
    public void setAgentDomainKeys(AgentDomainService agentDomainService) {
        this.agentDomainService = agentDomainService;
    }

    @Reference
    public void setLogger(Logger logger) {
        this.logger = logger;
    }

    @Reference
    public void setAgentCipherManager(AgentCipherManager agentCipherManager) {
        this.agentCipherManager = agentCipherManager;
    }

    @Reference
    public void setAgentInstanceManager(AgentInstanceManager agentInstanceManager) {
        this.agentInstanceManager = agentInstanceManager;
    }

    @Override
    protected String uriName() {
        return ShellService.REMOTE_SHELL_URI;
    }

    @Override
    protected String doProcess(byte[] requestData, HttpRequest httpRequest) throws Throwable {
        Map<?, ?> request;
        try {
            request = json.fromJson(new String(requestData, StandardCharsets.UTF_8), Map.class);
        } catch (Exception e) {
            // 解密后报文的解析异常不得外泄：Jackson 异常消息携带请求明文，只透出类型
            throw new IllegalArgumentException("invalid shell payload: " + e.getClass().getSimpleName());
        }

        if (!"execute".equals(request.get("op"))) {
            throw new IllegalArgumentException("invalid op");
        }

        ShellResult result = shellService.execute(request);
        return json.toJson(result);
    }
}
