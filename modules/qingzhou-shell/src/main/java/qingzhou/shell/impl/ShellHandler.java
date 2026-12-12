package qingzhou.shell.impl;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Reference;
import qingzhou.common.Logs;
import qingzhou.crypto.EpochKeyRotatingCipher;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.http.client.HttpClient;
import qingzhou.http.client.HttpMethod;
import qingzhou.http.client.Response;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.logger.audit.AuditEvent;
import qingzhou.logger.audit.AuditLogger;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;
import qingzhou.registry.AgentDomainService;
import qingzhou.registry.Constants;
import qingzhou.registry.PermissionChecker;
import qingzhou.registry.Registry;
import qingzhou.shell.ShellResult;
import qingzhou.shell.ShellService;

/**
 * 中心 WebShell 入口：shell_roles 角色闸门（未配置即全关）+ 命令目录（内建基线 + 配置文件自定义）
 * + 执行（本地直执行 / 远端经加密通道委派 agent）+ 逐次审计。
 * 执行前经 {@link ShellCommand#validate} 统一危险校验（中心与 agent 两侧一致，双保险），裁决仍在执行点完成。
 */
@Component(configurationPid = "qingzhou-shell", configurationPolicy = ConfigurationPolicy.REQUIRE,
        property = {HttpHandler.HANDLE_PATH + "=/registry/shell", HttpHandler.HANDLE_PATH_ABSOLUTE + "=true",
                HttpHandler.HANDLE_METHODS + "=POST",
                MetricProvider.PROVIDER_ID + "=" + ShellService.METRIC_PROVIDER_ID},
        service = {HttpHandler.class, MetricProvider.class})
public class ShellHandler implements HttpHandler, MetricProvider {
    private static final int MAX_BODY_BYTES = 4096;
    private static final Pattern COMMAND_PATTERN = Pattern.compile("[a-z][a-z0-9_-]{0,31}");
    private static final String FILE_NAME = "shell-commands.conf";
    // 须大于 agent 侧最大命令超时（30s）：让 agent 先给出超时结果，而不是中心先断连
    private static final int TIMEOUT_MILLIS = 35_000;

    @Reference
    private Json json;
    @Reference
    private Logger logger;
    @Reference
    private AuditLogger auditLogger;
    @Reference
    private ShellService shellService;
    @Reference
    private Registry registry;
    @Reference
    private AgentDomainService agentDomainService;
    @Reference
    private HttpClient httpClient;

    // 默认空 = 功能关闭（fail-closed）：与 PermissionChecker 的「未声明即拒绝」同一口径
    private String shellRoles;
    private Path file;
    private long lastModified = -1;
    private Map<String, ShellCommand> custom = new LinkedHashMap<>();

    private final AtomicLong ok = new AtomicLong();
    private final AtomicLong denied = new AtomicLong();
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();

    @Activate
    public void init(Map<String, String> config) {
        shellRoles = config.get("shell_roles");
        String instanceDir = config.get("qingzhou.instance");
        if (instanceDir == null || instanceDir.isEmpty()) {
            throw new IllegalArgumentException("missing qingzhou.instance");
        }
        file = Paths.get(instanceDir, "conf", FILE_NAME);
        reloadIfChanged();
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
            logger.warn("shell forbidden: instance=" + Logs.sanitize(instanceId) + ", user=" + Logs.sanitize(httpRequest.getPrincipal()));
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
            result.put("commands", new ArrayList<>(merged(os).keySet()));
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
        if (command == null || !COMMAND_PATTERN.matcher(command).matches()) {
            rejected.incrementAndGet();
            audit(httpRequest, instanceId, "-", "failure", "invalid command");
            httpResponse.status(400).finish();
            return;
        }

        try {
            String os = osOf(instanceId);
            ShellCommand shellCommand = merged(os).get(command);
            if (shellCommand == null) {
                throw new IllegalArgumentException("unknown command");
            }
            ShellCommand.validate(shellCommand);

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("op", "execute");
            payload.put("command", shellCommand.argv.get(0));
            payload.put("argv", shellCommand.argv);

            String resultJson;
            int exitCode;
            if (Constants.LOCAL_INSTANCE_ID.equals(instanceId)) {
                ShellResult result = shellService.execute(payload);
                resultJson = json.toJson(result);
                exitCode = result.exitCode;
            } else {
                resultJson = callRemote(instanceId, json.toJson(payload));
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
            logger.error("shell execute failed: instance=" + Logs.sanitize(instanceId), e);
            audit(httpRequest, instanceId, command, "failure", "error=" + e.getClass().getSimpleName());
            httpResponse.status(502).send("shell request failed").finish();
        }
    }

    // 内建目录按目标 OS 过滤后合并自定义命令；内建优先，自定义无法覆盖内建
    private synchronized Map<String, ShellCommand> merged(String os) {
        reloadIfChanged();
        Map<String, ShellCommand> merged = new LinkedHashMap<>(ShellCommand.forOs(os));
        merged.putAll(custom);
        return merged;
    }

    private synchronized void reloadIfChanged() {
        long mtime;
        try {
            mtime = Files.exists(file) ? Files.getLastModifiedTime(file).toMillis() : -1;
        } catch (IOException e) {
            return; // 读 mtime 失败：保持现状
        }
        if (mtime == lastModified) return;
        lastModified = mtime;
        custom = load();
    }

    private Map<String, ShellCommand> load() {
        Map<String, ShellCommand> map = new LinkedHashMap<>();
        if (!Files.isRegularFile(file)) return map;
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            warn("read shell-commands.conf failed: " + e.getClass().getSimpleName());
            return custom; // 读失败保留上一份
        }

        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] argv = line.split("\\s+");
            String name = argv[0];

            ShellCommand command = ShellCommand.of(argv);
            try {
                ShellCommand.validate(command);
            } catch (IllegalArgumentException e) {
                warn("skip shell-commands.conf line " + (i + 1) + " (" + name + "): " + e.getMessage());
                continue;
            }
            if (ShellCommand.forOs("linux").containsKey(name) || ShellCommand.forOs("windows").containsKey(name)) {
                warn("skip shell-commands.conf line " + (i + 1) + ": duplicate builtin command " + name);
                continue;
            }
            map.put(name, command);
        }
        return map;
    }

    private void warn(String message) {
        if (logger != null) logger.warn(message);
    }

    // 远端委派：信封加密 + AAD 绑定与防重放由实现完成，调用方不接触密文与密钥
    private String callRemote(String instanceId, String requestJson) throws Exception {
        InstanceInfo instance = registry.getRemoteInstance(instanceId);
        if (instance == null) { // 并发契约：健康检查可能随时移除实例
            throw new IllegalArgumentException("unknown instance");
        }

        String protocol = instance.isSslEnabled() ? "https" : "http";
        String url = protocol + "://" + instance.getHost() + ":" + instance.getPort()
                + instance.getContextPath() + "/agent" + ShellService.REMOTE_SHELL_URI;

        EpochKeyRotatingCipher cipher = agentDomainService.getInstanceCipher(
                instance.getDomain(), instance.getInstanceSecret());
        byte[] aad = agentDomainService.aadForAgent(instance.getId(), ShellService.REMOTE_SHELL_URI);
        byte[] encrypted = cipher.encrypt(requestJson.getBytes(StandardCharsets.UTF_8), aad);
        Response response = httpClient.send(httpClient.buildRequest(url)
                .trustAllCertificates() // 受控内网降级：跳过注册中心自签证书校验，需 allow_ssl_trust_all=true
                .connectTimeout(TIMEOUT_MILLIS)
                .readTimeout(TIMEOUT_MILLIS)
                .method(HttpMethod.POST)
                .body(encrypted));
        if (response.getStatus() != 200) {
            throw new IllegalStateException("remote shell failed [" + response.getStatus() + "]");
        }
        byte[] body = response.getBody();
        if (body == null || body.length == 0) {
            throw new IllegalStateException("empty shell response");
        }
        return new String(cipher.decrypt(body, agentDomainService.responseAad(aad)), StandardCharsets.UTF_8);
    }

    // 归一化为 windows/linux：本机与远端都取原始 os 字符串，统一经 isWindowsOs 归一化
    private String osOf(String instanceId) {
        String os;
        if (Constants.LOCAL_INSTANCE_ID.equals(instanceId)) {
            os = System.getProperty("os.name", "");
        } else {
            InstanceInfo info = registry.getRemoteInstance(instanceId);
            if (info == null) {
                throw new IllegalArgumentException("unknown instance");
            }
            os = info.getOs();
        }
        return ShellCommand.isWindowsOs(os) ? "windows" : "linux";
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
    private void audit(HttpRequest httpRequest, String instanceId, String command, String result, String detail) {
        String commandText = command == null || command.isEmpty() ? "-" : command;
        String detailText = "command=" + commandText + (detail == null || detail.isEmpty() ? "" : " " + detail);
        auditLogger.record(AuditEvent.of(httpRequest.getPrincipal(), "shell", "instance",
                instanceId, result, httpRequest.getRemoteHost(), httpRequest.getTraceId(), detailText));
    }

    private static String instanceId(HttpRequest httpRequest) {
        return httpRequest.getPath();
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
