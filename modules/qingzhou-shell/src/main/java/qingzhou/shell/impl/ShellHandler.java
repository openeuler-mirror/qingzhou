package qingzhou.shell.impl;

import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Reference;
import qingzhou.common.Logs;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.logger.audit.AuditEvent;
import qingzhou.logger.audit.AuditLogger;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;
import qingzhou.registry.Constants;
import qingzhou.registry.PermissionChecker;
import qingzhou.shell.ShellService;
import qingzhou.shell.impl.ShellCommand.Os;

/**
 * 中心 WebShell 入口：shell_roles 角色闸门（未配置即全关）+ 命令目录 {@link ShellCatalog}
 * + 执行（本地直执行 / 远端经 {@link ShellRemote} 委派 agent）+ 逐次审计。
 * 执行前经 {@link ShellCommand#validate} 统一危险校验（中心与 agent 两侧一致，双保险），裁决仍在执行点完成。
 */
@Component(configurationPid = "qingzhou-shell", configurationPolicy = ConfigurationPolicy.REQUIRE,
        property = {HttpHandler.HANDLE_PATH + "=/", HttpHandler.HANDLE_METHODS + "=POST",
                MetricProvider.PROVIDER_ID + "=" + ShellService.METRIC_PROVIDER_ID})
public class ShellHandler implements HttpHandler, MetricProvider {
    private static final int MAX_BODY_BYTES = 4096;
    // 本 bundle 挂载在 /shell 下：getPath() 已剥离全局 context_path，但保留 bundle 前缀（如 /shell/<instanceId>），
    // 需再剥掉 /shell/ 才是实例编号；口径与 StaticResource 剥 /web 前缀一致
    private static final String PATH_PREFIX = "/shell/";

    @Reference
    private Json json;
    @Reference
    private Logger logger;
    @Reference
    private AuditLogger auditLogger;
    @Reference
    private ShellService shellService;
    @Reference
    private ShellRemote shellRemote;
    @Reference
    private PermissionChecker permissionChecker;

    // 默认空 = 功能关闭（fail-closed）：与 PermissionChecker 的「未声明即拒绝」同一口径
    private String shellRoles;
    private ShellCatalog catalog;

    private final AtomicLong ok = new AtomicLong();
    private final AtomicLong denied = new AtomicLong();
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();

    @Activate
    void init(Map<String, String> config) {
        String instanceDir = config.get("qingzhou.instance");
        shellRoles = config.get("shell_roles");
        catalog = new ShellCatalog(Paths.get(instanceDir, "conf"), logger);
    }

    @Override
    public void handle(HttpRequest httpRequest, HttpResponse httpResponse) {
        String instanceId = instanceId(httpRequest);
        Map<?, ?> body = instanceId == null ? null : parseBody(httpRequest);
        if (body == null) {
            httpResponse.status(400).finish();
            return;
        }
        String op = body.get("op") instanceof String ? (String) body.get("op") : null;

        if (!permissionChecker.matchesRoles(httpRequest.getRoles(), shellRoles)) {
            denied.incrementAndGet();
            logger.warn("shell forbidden: instance=" + Logs.sanitize(instanceId) + ", user=" + Logs.sanitize(httpRequest.getPrincipal()));
            if ("execute".equals(op)) {
                audit(httpRequest, instanceId, commandOf(body), false, "forbidden");
            }
            httpResponse.status(403).send("Forbidden").finish();
            return;
        }

        if ("catalog".equals(op)) {
            handleCatalog(instanceId, httpResponse);
        } else if ("execute".equals(op)) {
            handleExecute(httpRequest, httpResponse, instanceId, body);
        } else {
            httpResponse.status(400).finish();
        }
    }

    private void handleCatalog(String instanceId, HttpResponse httpResponse) {
        try {
            Os os = shellRemote.os(instanceId);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("os", os.name().toLowerCase(Locale.ROOT)); // 对外仍输出 windows/linux
            result.put("commands", new ArrayList<>(catalog.commands(os).keySet()));
            httpResponse.contentTypeJsonUtf8().send(json.toJson(result));
        } catch (IllegalArgumentException e) {
            httpResponse.status(400).finish();
        } catch (Exception e) {
            logger.error("shell catalog failed: instance=" + Logs.sanitize(instanceId), e);
            httpResponse.status(502).send("shell request failed").finish();
        }
    }

    private void handleExecute(HttpRequest httpRequest, HttpResponse httpResponse, String instanceId, Map<?, ?> body) {
        String command = commandOf(body);
        if (command == null || ShellCommand.isInvalidName(command)) {
            rejected.incrementAndGet();
            audit(httpRequest, instanceId, "-", false, "invalid command");
            httpResponse.status(400).finish();
            return;
        }

        try {
            ShellCommand shellCommand = catalog.commands(shellRemote.os(instanceId)).get(command);
            if (shellCommand == null) {
                throw new IllegalArgumentException("unknown command");
            }
            ShellCommand.validate(shellCommand);

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("op", "execute");
            payload.put("command", shellCommand.argv.get(0));
            payload.put("argv", shellCommand.argv);

            String resultJson = Constants.LOCAL_INSTANCE_ID.equals(instanceId)
                    ? json.toJson(shellService.execute(payload))
                    : shellRemote.execute(instanceId, json.toJson(payload));
            ok.incrementAndGet();
            audit(httpRequest, instanceId, command, true, "exitCode=" + exitCodeOf(resultJson));
            httpResponse.contentTypeJsonUtf8().send(resultJson);
        } catch (IllegalArgumentException e) { // 未知/离线实例，或未知/危险命令
            rejected.incrementAndGet();
            audit(httpRequest, instanceId, command, false,
                    e.getMessage() == null ? "rejected" : e.getMessage());
            httpResponse.status(400).finish();
        } catch (Exception e) {
            errors.incrementAndGet();
            logger.error("shell execute failed: instance=" + Logs.sanitize(instanceId), e);
            audit(httpRequest, instanceId, command, false, "error=" + e.getClass().getSimpleName());
            httpResponse.status(502).send("shell request failed").finish();
        }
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
    private void audit(HttpRequest httpRequest, String instanceId, String command, boolean success, String detail) {
        String commandText = command == null || command.isEmpty() ? "-" : command;
        String detailText = "command=" + commandText + (detail == null || detail.isEmpty() ? "" : " " + detail);
        auditLogger.record(AuditEvent.of(httpRequest.getPrincipal(), "shell", "instance",
                instanceId, success, httpRequest.getRemoteHost(), httpRequest.getTraceId(), detailText,
                httpRequest.getHeader("User-Agent")));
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

    private static String instanceId(HttpRequest httpRequest) {
        return instanceIdOf(httpRequest.getPath());
    }

    // 剥掉 /shell/ 前缀得到实例编号：null/越界/含多余路径段时返回 null（由调用方按 400 处理）
    static String instanceIdOf(String path) {
        if (path == null || !path.startsWith(PATH_PREFIX)) return null;
        String rest = path.substring(PATH_PREFIX.length());
        return rest.isEmpty() || rest.contains("/") ? null : rest;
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
