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
 * WebShell 端点：只应答内建目录命令或中心授权的自定义只读命令。
 * 内建命令用本地固定 argv；自定义命令的 argv / 超时由中心下发，执行前由
 * {@link ShellService} 统一危险校验（与中心同口径，双保险），裁决仍在执行点完成。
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
