package qingzhou.registry.web;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Reference;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.logger.audit.AuditEvent;
import qingzhou.logger.audit.AuditLogger;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;
import qingzhou.registry.AgentShellService;
import qingzhou.registry.BuiltinShellCatalog;
import qingzhou.registry.Constants;
import qingzhou.registry.PermissionChecker;
import qingzhou.registry.Registry;
import qingzhou.registry.ShellCommand;
import qingzhou.registry.ShellCommandValidator;
import qingzhou.registry.ShellExecutor;
import qingzhou.registry.ShellResult;
import qingzhou.registry.impl.ShellCatalogStore;

/**
 * 实例中心 WebShell 入口：shell_roles 角色闸门（未配置即全关）+ 命令名格式校验 + 逐次审计。
 * 命令目录 = 内建基线 + 中心配置文件自定义命令（见 {@link ShellCatalogStore}），
 * 执行前经 {@link ShellCommandValidator} 统一危险校验（中心与 agent 两侧一致，双保险）。
 * 本实例（-）在中心进程内直接执行，远端实例经 AgentShellService 加密通道委派 agent；
 * 本层校验只挡脏输入与明显危险命令，最终裁决仍在执行点完成。
 */
@Component(configurationPid = "qingzhou-registry", configurationPolicy = ConfigurationPolicy.REQUIRE,
        property = {HttpHandler.HANDLE_PATH + "=/shell", HttpHandler.HANDLE_METHODS + "=POST",
                MetricProvider.PROVIDER_ID + "=registry"},
        service = {HttpHandler.class, MetricProvider.class})
public class ShellHandler implements HttpHandler, MetricProvider {
    private static final String PATH_PREFIX = "/registry/shell/"; // HANDLE_PATH=/shell 加上 qingzhou-registry 的 bundle 前缀
    // 请求体只承载 op 与命令名：超限直接拒绝，不让畸形报文进入解析
    private static final int MAX_BODY_BYTES = 4096;
    private static final Pattern COMMAND_PATTERN = Pattern.compile("[a-z][a-z0-9_-]{0,31}");

    @Reference
    private Json json;
    @Reference
    private Logger logger;
    @Reference
    private AuditLogger auditLogger;
    @Reference
    private AgentShellService agentShellService;
    @Reference
    private ShellExecutor shellExecutor;
    @Reference
    private Registry registry;
    @Reference
    private ShellCatalogStore shellCatalogStore;

    // 默认空 = 功能关闭（fail-closed）：与 PermissionChecker 的「未声明即拒绝」同一口径
    private String shellRoles;

    private final AtomicLong ok = new AtomicLong();
    private final AtomicLong denied = new AtomicLong();
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();

    @Activate
    public void init(Map<String, String> config) {
        shellRoles = config.get("shell_roles");
    }

    @Override
    public void handle(HttpRequest httpRequest, HttpResponse httpResponse) {
        String instanceId = instanceId(httpRequest);
        if (instanceId == null) {
            httpResponse.status(400).finish();
            return;
        }

        Map<?, ?> body = parseBody(httpRequest);
        if (body == null) {
            httpResponse.status(400).finish();
            return;
        }
        String op = body.get("op") instanceof String ? (String) body.get("op") : null;

        if (!PermissionChecker.matchesRoles(httpRequest.getRoles(), shellRoles)) {
            denied.incrementAndGet();
            logger.warn("shell forbidden: instance=" + forLog(instanceId) + ", user=" + forLog(httpRequest.getPrincipal()));
            if ("execute".equals(op)) {
                audit(httpRequest, instanceId, commandOf(body), "failure", "forbidden");
            }
            httpResponse.status(403).send("Forbidden").finish();
            return;
        }

        if ("catalog".equals(op)) {
            handleCatalog(instanceId, httpResponse);
            return;
        }
        if ("execute".equals(op)) {
            handleExecute(httpRequest, httpResponse, instanceId, body);
            return;
        }
        httpResponse.status(400).finish();
    }

    private void handleCatalog(String instanceId, HttpResponse httpResponse) {
        try {
            String os = osOf(instanceId);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("os", os);
            result.put("commands", new ArrayList<>(shellCatalogStore.merged(os).keySet()));
            httpResponse.contentTypeJsonUtf8().send(json.toJson(result));
        } catch (IllegalArgumentException e) {
            httpResponse.status(400).finish();
        } catch (Exception e) {
            logger.error("shell catalog failed: instance=" + forLog(instanceId), e);
            httpResponse.status(502).send("shell request failed").finish();
        }
    }

    private void handleExecute(HttpRequest httpRequest, HttpResponse httpResponse, String instanceId, Map<?, ?> body) {
        String command = commandOf(body);
        if (command == null || !COMMAND_PATTERN.matcher(command).matches()) {
            rejected.incrementAndGet();
            audit(httpRequest, instanceId, "-", "failure", "invalid command");
            httpResponse.status(400).finish();
            return;
        }

        try {
            String os = osOf(instanceId);
            ShellCommand shellCommand = shellCatalogStore.merged(os).get(command);
            if (shellCommand == null) {
                throw new IllegalArgumentException("unknown command");
            }
            ShellCommandValidator.validate(shellCommand);

            String resultJson;
            int exitCode;
            if (Constants.LOCAL_INSTANCE_ID.equals(instanceId)) {
                ShellResult result = shellExecutor.execute(shellCommand);
                resultJson = json.toJson(result.toMap());
                exitCode = result.exitCode;
            } else {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("op", "execute");
                payload.put("command", shellCommand.name);
                payload.put("argv", shellCommand.argv);
                payload.put("timeoutMillis", shellCommand.timeoutMillis);
                resultJson = agentShellService.call(instanceId, json.toJson(payload));
                exitCode = exitCodeOf(resultJson);
            }
            ok.incrementAndGet();
            audit(httpRequest, instanceId, command, "success", "exitCode=" + exitCode);
            httpResponse.contentTypeJsonUtf8().send(resultJson);
        } catch (IllegalArgumentException e) { // 未知/离线实例，或未知/危险命令
            rejected.incrementAndGet();
            audit(httpRequest, instanceId, command, "failure",
                    e.getMessage() == null ? "rejected" : e.getMessage());
            httpResponse.status(400).finish();
        } catch (Exception e) {
            errors.incrementAndGet();
            logger.error("shell execute failed: instance=" + forLog(instanceId), e);
            audit(httpRequest, instanceId, command, "failure", "error=" + e.getClass().getSimpleName());
            httpResponse.status(502).send("shell request failed").finish();
        }
    }

    // 归一化为 windows/linux：本机用 osName()，远端用实例上报的完整 os 字符串（含 os.name）
    private String osOf(String instanceId) {
        String os;
        if (Constants.LOCAL_INSTANCE_ID.equals(instanceId)) {
            os = BuiltinShellCatalog.osName();
        } else {
            InstanceInfo info = registry.getRemoteInstance(instanceId);
            if (info == null) {
                throw new IllegalArgumentException("unknown instance");
            }
            os = info.getOs();
        }
        return BuiltinShellCatalog.isWindowsOs(os) ? "windows" : "linux";
    }

    private int exitCodeOf(String resultJson) {
        try {
            Object exitCode = json.fromJson(resultJson, Map.class).get("exitCode");
            return exitCode instanceof Number ? ((Number) exitCode).intValue() : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    // 主机级命令通道虽只读，仍按 Invoke 对「无法判定读写的动作按写保守处理」的同一口径逐次审计；catalog 不审计。
    // 对象列只放实例（命令拼进 targetId 会被列宽截断而看不见），命令作为动作参数放 detail 首位，关键字检索整行仍可命中
    private void audit(HttpRequest httpRequest, String instanceId, String command, String result, String detail) {
        String commandText = command == null || command.isEmpty() ? "-" : command;
        String detailText = "command=" + commandText + (detail == null || detail.isEmpty() ? "" : " " + detail);
        auditLogger.record(AuditEvent.of(httpRequest.getPrincipal(), "shell", "instance",
                instanceId, result, httpRequest.getRemoteHost(), httpRequest.getTraceId(), detailText));
    }

    private static String instanceId(HttpRequest httpRequest) {
        String path = httpRequest.getPath();
        if (!path.startsWith(PATH_PREFIX)) return null;
        String rest = path.substring(PATH_PREFIX.length());
        return rest.isEmpty() || rest.contains("/") ? null : rest;
    }

    private Map<?, ?> parseBody(HttpRequest httpRequest) {
        byte[] body = httpRequest.getBody();
        if (body == null || body.length == 0 || body.length > MAX_BODY_BYTES) return null;
        try {
            return json.fromJson(new String(body, StandardCharsets.UTF_8), Map.class);
        } catch (Exception e) {
            return null;
        }
    }

    private static String commandOf(Map<?, ?> body) {
        Object command = body.get("command");
        return command instanceof String ? (String) command : null;
    }

    // 请求来源字段不可信：入日志前剔除控制字符
    private static String forLog(String value) {
        return value == null ? "null" : value.replaceAll("\\p{Cntrl}", "?");
    }

    @Override
    public Set<Metric> collectMetrics() {
        Set<Metric> metrics = new HashSet<>();
        metrics.add(Metric.of("shell_requests_total", ok.get(), Metric.Type.COUNTER,
                Collections.singletonMap("result", "ok")));
        metrics.add(Metric.of("shell_requests_total", denied.get(), Metric.Type.COUNTER,
                Collections.singletonMap("result", "denied")));
        metrics.add(Metric.of("shell_requests_total", rejected.get(), Metric.Type.COUNTER,
                Collections.singletonMap("result", "rejected")));
        metrics.add(Metric.of("shell_requests_total", errors.get(), Metric.Type.COUNTER,
                Collections.singletonMap("result", "error")));
        return metrics;
    }
}
