package qingzhou.agent;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.registry.AgentDomainService;
import qingzhou.registry.Constants;
import qingzhou.registry.ShellCatalog;
import qingzhou.registry.ShellCommand;
import qingzhou.registry.ShellExecutor;
import qingzhou.registry.ShellResult;

/**
 * WebShell 端点：只应答白名单内的零参数只读命令，命令名→固定 argv 的裁决在执行点完成。
 * 信封加密、AAD 绑定与防重放由基座承担，与 invoke/metrics 同一攻击面。
 */
@Component(property = {
        HttpHandler.HANDLE_PATH + "=" + Constants.REMOTE_SHELL_URI,
        HttpHandler.HANDLE_NO_AUTH + "=true",
        HttpHandler.HANDLE_METHODS + "=POST"},
        service = HttpHandler.class)
public class Shell extends AbstractAgentHandler {
    @Reference
    private Json json;
    @Reference
    private ShellExecutor shellExecutor;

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
        return Constants.REMOTE_SHELL_URI;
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

        Object op = request.get("op");
        if ("catalog".equals(op)) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("os", ShellCatalog.osName());
            result.put("commands", new ArrayList<>(ShellCatalog.forCurrentOs().keySet()));
            return json.toJson(result);
        }
        if ("execute".equals(op)) {
            Object command = request.get("command");
            if (!(command instanceof String)) {
                throw new IllegalArgumentException("missing command");
            }
            ShellCommand shellCommand = ShellCatalog.forCurrentOs().get(command);
            if (shellCommand == null) { // 不回显输入：消息经基座入日志
                throw new IllegalArgumentException("unknown command");
            }
            ShellResult result = shellExecutor.execute(shellCommand);
            return json.toJson(result.toMap());
        }
        throw new IllegalArgumentException("invalid op");
    }
}