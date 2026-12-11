package qingzhou.agent;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.registry.AgentDomainService;
import qingzhou.registry.BuiltinShellCatalog;
import qingzhou.registry.Constants;
import qingzhou.registry.ShellCommand;
import qingzhou.registry.ShellCommandValidator;
import qingzhou.registry.ShellExecutor;
import qingzhou.registry.ShellResult;

/**
 * WebShell 端点：只应答内建目录命令或中心授权的自定义只读命令。
 * 内建命令用本地固定 argv；自定义命令的 argv / 超时由中心下发，执行前统一过
 * {@link ShellCommandValidator} 危险校验（与中心同口径，双保险），裁决仍在执行点完成。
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

        if (!"execute".equals(request.get("op"))) {
            throw new IllegalArgumentException("invalid op");
        }

        Object nameObj = request.get("command");
        if (!(nameObj instanceof String)) {
            throw new IllegalArgumentException("missing command");
        }
        String name = (String) nameObj;

        ShellCommand shellCommand = BuiltinShellCatalog.forCurrentOs().get(name);
        if (shellCommand == null) { // 内建外一律视为中心授权的自定义命令，argv/超时由中心下发
            shellCommand = customCommand(request, name);
        }
        ShellCommandValidator.validate(shellCommand);
        ShellResult result = shellExecutor.execute(shellCommand);
        return json.toJson(result.toMap());
    }

    private ShellCommand customCommand(Map<?, ?> request, String name) {
        Object argvObj = request.get("argv");
        Object timeoutObj = request.get("timeoutMillis");
        if (!(argvObj instanceof List) || !(timeoutObj instanceof Number)) {
            throw new IllegalArgumentException("missing argv");
        }
        List<?> argvList = (List<?>) argvObj;
        String[] argv = new String[argvList.size()];
        for (int i = 0; i < argv.length; i++) {
            if (!(argvList.get(i) instanceof String)) {
                throw new IllegalArgumentException("invalid argv");
            }
            argv[i] = (String) argvList.get(i);
        }
        long timeout = ((Number) timeoutObj).longValue();
        return ShellCommand.of(name, timeout, argv);
    }
}
