package qingzhou.registry.impl;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.osgi.service.component.annotations.*;
import qingzhou.common.Configs;
import qingzhou.common.ContextPath;
import qingzhou.crypto.EpochKeyRotatingCipher;
import qingzhou.dto.meta.AppMeta;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.http.server.*;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;
import qingzhou.registry.*;

@Component(configurationPid = "qingzhou-registry", configurationPolicy = ConfigurationPolicy.REQUIRE,
        property = {
                HttpHandler.HANDLE_PATH + "=" + Constants.REMOTE_REGISTER_URI,
                HttpHandler.HANDLE_NO_AUTH + "=true",
                HttpHandler.HANDLE_METHODS + "=POST",
                MetricProvider.PROVIDER_ID + "=registry"},
        service = {HttpHandler.class, MetricProvider.class})
public class Register implements HttpHandler, MetricProvider {
    // 注册报文上限：需容纳全部应用的 models/fields/actions/menus/i18ns 元数据与图标 base64（单图标 64KB，约 87KB/应用），
    // 取 5MB 兜底解析前内存消耗；超限直接 413，不截断报文
    private static final int MAX_REGISTER_BODY = 5 * 1024 * 1024;
    // 实例 ID 与实例密钥都是契约级令牌（分别作注册表键/AAD 上下文、每实例密钥派生输入）：限定安全字符集与长度
    private static final int MAX_TOKEN_CHARS = 128;
    // 注册表容量兜底：持有域密钥即可注册任意多伪实例，而单实例元数据最大 1MB
    private static final int MAX_REMOTE_INSTANCES = 1000;

    @Reference
    private Logger logger;
    @Reference
    private Registry registry;
    @Reference
    private Json json;
    @Reference
    private AgentDomainService agentDomainService;

    private Timer timer;
    // 是否采信 agent 自报地址：仅反代/NAT 部署需要，默认关闭以免域内成员把流量导向任意地址
    private boolean trustAdvertisedHost;

    // 注册结果口径：成功按新登记/续期分列，拒绝按原因分列，超时剔除单列
    private final AtomicLong newInstances = new AtomicLong();
    private final AtomicLong renewedInstances = new AtomicLong();
    private final AtomicLong expiredInstances = new AtomicLong();
    private final Map<String, AtomicLong> rejections = new ConcurrentHashMap<>();

    // 健康检查自身的时间口径：固定延迟任务被拖慢只会让过期实例长期滞留，剔除计数看不出这一滞后
    private volatile long lastHealthCheckAt;
    private volatile long lastHealthCheckMillis;
    private long timeoutMillis;

    @Activate
    public void start(Map<String, String> config) {
        Configs configs = new Configs(config);
        long healthCheckIntervalMillis = 1000L * configs.atLeast("health_check_interval_seconds", 1, 6);
        long expireTimeoutMillis = 1000L * configs.atLeast("expire_timeout_seconds", 5, 12);
        timeoutMillis = expireTimeoutMillis;
        // 视为「本轮尚未完成」的计时起点：积压期越长，该值越大
        lastHealthCheckAt = System.currentTimeMillis();
        trustAdvertisedHost = configs.getOrDefault("trust_advertised_host", false);
        timer = new Timer("registry-health-check");
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                long startedAt = System.currentTimeMillis();
                Set<String> toRemove = new HashSet<>();
                for (String next : registry.getAllRemoteInstances()) {
                    InstanceInfo remoteInstance = registry.getRemoteInstance(next);
                    if (remoteInstance != null) {
                        long lastRefreshTime = remoteInstance.getRefreshTime();
                        if (lastRefreshTime + expireTimeoutMillis < System.currentTimeMillis()) {
                            toRemove.add(next);
                        }
                    }
                }
                toRemove.forEach(registry::removeRemoteInstance);
                expiredInstances.addAndGet(toRemove.size());
                lastHealthCheckAt = System.currentTimeMillis();
                lastHealthCheckMillis = lastHealthCheckAt - startedAt;
            }
        }, healthCheckIntervalMillis, healthCheckIntervalMillis);
    }

    @Deactivate
    public void stop() {
        if (timer != null) {
            timer.cancel();
        }
    }

    /**
     * 集群入网口径：拒绝原因直接指向配置错配（decrypt_failed/illegal_domain）或容量与输入问题。
     */
    @Override
    public Set<Metric> collectMetrics() {
        Set<Metric> metrics = new HashSet<>();
        metrics.add(Metric.of("register_total", newInstances.get(), Metric.Type.COUNTER,
                Collections.singletonMap("type", "new"), "Instance registrations handled, by type"));
        metrics.add(Metric.of("register_total", renewedInstances.get(), Metric.Type.COUNTER,
                Collections.singletonMap("type", "renew"), "Instance registrations handled, by type"));
        metrics.add(Metric.of("instances_expired_total", expiredInstances.get(), Metric.Type.COUNTER,
                "Remote instances evicted because their heartbeat timed out"));
        metrics.add(Metric.of("remote_instances_stale", staleInstances(), Metric.Type.GAUGE,
                "Remote instances whose last heartbeat already exceeds the configured timeout"));
        metrics.add(Metric.of("health_check_age_seconds", healthCheckAgeSeconds(), Metric.Type.GAUGE,
                "Seconds since the last completed remote-instance health check round"));
        metrics.add(Metric.of("health_check_round_millis", lastHealthCheckMillis, Metric.Type.GAUGE,
                "Duration of the last remote-instance health check round"));
        for (Map.Entry<String, AtomicLong> rejection : rejections.entrySet()) {
            metrics.add(Metric.of("register_rejected_total", rejection.getValue().get(), Metric.Type.COUNTER,
                    Collections.singletonMap("reason", rejection.getKey()), "Registrations rejected, by reason"));
        }
        return metrics;
    }

    // 只读遍历注册表：剔除滞后时该值会持续大于 0，比累计剔除数更早暴露问题
    private long staleInstances() {
        long now = System.currentTimeMillis();
        long stale = 0;
        for (String instanceId : registry.getAllRemoteInstances()) {
            InstanceInfo instance = registry.getRemoteInstance(instanceId);
            if (instance != null && instance.getRefreshTime() + timeoutMillis < now) stale++;
        }
        return stale;
    }

    private long healthCheckAgeSeconds() {
        return (System.currentTimeMillis() - lastHealthCheckAt) / 1000L;
    }

    private void reject(String reason) {
        rejections.computeIfAbsent(reason, key -> new AtomicLong()).incrementAndGet();
    }

    @Override
    public void handle(HttpRequest httpRequest, HttpResponse httpResponse) {
        try {
            handleRegistration(httpRequest, httpResponse);
        } catch (RegistrationException e) {
            logger.warn(e.getMessage());
            reject(e.reason);
            httpResponse.status(e.status);
        } catch (Exception e) {
            // 兜底仅剩内部错误（落表/加密/发送）：解密、解析、参数校验均以 RegistrationException 在 400 收敛
            logger.error("failed to finalize registration", e);
            reject("internal");
            httpResponse.status(500);
        }
    }

    private void handleRegistration(HttpRequest httpRequest, HttpResponse httpResponse) throws Exception {
        byte[] requestBody = requireBody(httpRequest);
        String domainId = requireDomain(httpRequest);

        // 无 instanceId 时为新实例，有则为续期。该值同时用作注册表键与 AAD 上下文，须在边界层校验
        String renewInstanceId = httpRequest.getParameter(Constants.REMOTE_PARAMETER_INSTANCE_ID);
        if (renewInstanceId != null && isInvalidToken(renewInstanceId)) {
            throw new RegistrationException(400, "illegal_instance_id", "illegal instance id: " + forLog(renewInstanceId));
        }
        InstanceInfo exists = renewInstanceId == null ? null : registry.getRemoteInstance(renewInstanceId);

        // 已注册实例的续期用每实例密钥解密：仅真实实例可刷新自身，同域其他 agent 无法冒名续期；
        // 新实例首注册用域密钥解密（首注册时中心尚无该实例密钥，必须靠域密钥才能取得它）
        EpochKeyRotatingCipher cipher = exists == null
                ? agentDomainService.getDomainCipher(domainId)
                : agentDomainService.getInstanceCipher(domainId, exists.getInstanceSecret());
        byte[] aad = agentDomainService.aadForRegistry(domainId, renewInstanceId);
        byte[] requestData = decrypt(requestBody, aad, cipher);

        // 已存在只续期、不覆盖：即使同域成员冒名续期也已被上面的每实例密钥解密拦截
        if (exists != null) {
            exists.refreshTime();
            renewedInstances.incrementAndGet();
            httpResponse.status(304);
            return;
        }

        InstanceInfo instanceInfo = parseInstance(requestData);
        validateInstance(instanceInfo);
        register(instanceInfo, domainId, httpRequest, cipher, aad, httpResponse);
    }

    private byte[] requireBody(HttpRequest httpRequest) {
        byte[] requestBody = httpRequest.getBody();
        if (requestBody == null || requestBody.length == 0) {
            throw new RegistrationException(400, "empty_body", "registration body empty");
        }
        if (requestBody.length > MAX_REGISTER_BODY) {
            throw new RegistrationException(413, "body_too_large", "registration body exceeds " + MAX_REGISTER_BODY);
        }
        return requestBody;
    }

    // AAD 绑定，防报文挪域：统一 400 不回显配置状态差异，防域名枚举
    private String requireDomain(HttpRequest httpRequest) {
        String domainId = httpRequest.getParameter(Constants.REMOTE_PARAMETER_DOMAIN_ID);
        if (domainId == null || !agentDomainService.getAllAgentDomains().contains(domainId)) {
            throw new RegistrationException(400, "illegal_domain", "illegal agent-domain: " + forLog(domainId));
        }
        return domainId;
    }

    private byte[] decrypt(byte[] requestBody, byte[] aad, EpochKeyRotatingCipher cipher) {
        try {
            return cipher.decrypt(requestBody, aad);
        } catch (Exception e) {
            // 报文由请求方控制：密钥失配、时间窗、重放等解密失败属调用方问题，按 warn 记录并统一 400，
            // 不以 error+栈放大不可信输入造成的日志（agent 侧同策略）
            throw new RegistrationException(400, "decrypt_failed", "failed to decrypt registration: " + e.getMessage());
        }
    }

    private InstanceInfo parseInstance(byte[] requestData) {
        try {
            return json.fromJson(new String(requestData, StandardCharsets.UTF_8), InstanceInfo.class);
        } catch (Exception e) {
            // 解密后报文的解析异常不得外泄：Jackson 异常消息携带报文原文（含 instanceSecret），只记类型
            throw new RegistrationException(400, "invalid_payload", "invalid registration payload: " + e.getClass().getSimpleName());
        }
    }

    // 注册报文来自不可信请求：解密/解析只保证完整性与结构，字段语义须在落表前逐项校验并 fail-closed
    private void validateInstance(InstanceInfo instanceInfo) {
        if (instanceInfo.getPort() < 1 || instanceInfo.getPort() > 65535) {
            throw new RegistrationException(400, "illegal_port", "illegal agent port: " + instanceInfo.getPort());
        }
        // 该值由远端自报且直接拼进回连 URL：解密只保证完整性，须按服务端同一份归一化契约 fail-closed
        if (!ContextPath.isNormalized(instanceInfo.getContextPath())) {
            throw new RegistrationException(400, "illegal_context_path", "illegal agent context path");
        }
        // 实例密钥是 center→agent 方向的认证因子：缺失即无法安全下发指令，直接拒绝注册
        if (isInvalidToken(instanceInfo.getInstanceSecret())) {
            throw new RegistrationException(400, "invalid_secret", "missing or illegal instance secret");
        }
        // 实例 id 由 agent 生成，用作注册表键与 AAD 上下文：须按同一套令牌校验并在边界层拒绝
        if (isInvalidToken(instanceInfo.getId())) {
            throw new RegistrationException(400, "illegal_instance_id", "missing or illegal instance id");
        }
        // 应用编码是远端路由键（getRemoteApp 按其匹配）并直接进入日志：解密只保证完整性不保证内容，
        // 畸形元数据须在落表前拒绝；编码字符集不做限定，兼容既有非 ASCII 应用编码
        for (AppMeta appMeta : instanceInfo.getAppMetas()) {
            if (appMeta == null || appMeta.getApp() == null
                    || appMeta.getApp().code == null || appMeta.getApp().code.isEmpty()) {
                throw new RegistrationException(400, "invalid_app_meta", "illegal app meta in registration payload");
            }
            sanitizeIcon(appMeta);
        }
    }

    // 落表键即自报 id：先判冲突再落表，防止域内成员抢占他人 id；同一实例重注册按同 id 同 host:port 放行
    private void register(InstanceInfo instanceInfo, String domainId, HttpRequest httpRequest,
                          EpochKeyRotatingCipher cipher, byte[] aad, HttpResponse httpResponse) throws Exception {
        String instanceId = instanceInfo.getId();
        String host = resolveHost(httpRequest.getRemoteHost(), instanceInfo.getHost());
        InstanceInfo existingById = registry.getRemoteInstance(instanceId);
        boolean sameInstance = existingById != null
                && domainId.equals(existingById.getDomain())
                && host.equals(existingById.getHost())
                && instanceInfo.getPort() == existingById.getPort();
        if (existingById != null && !sameInstance) {
            throw new RegistrationException(400, "id_conflict", "instance id conflict: " + forLog(instanceId));
        }
        if (existingById == null && registry.getAllRemoteInstances().size() >= MAX_REMOTE_INSTANCES) {
            throw new RegistrationException(503, "quota_exceeded", "remote instance quota exceeded: " + MAX_REMOTE_INSTANCES);
        }

        // 先落表再响应：响应丢失仅让 agent 下一周期重注册（旧条目按超时淘汰）；
        // 反之若先响应，落表失败会让 agent 在下一周期内处于"自认为已注册"的错误状态
        addRemoteInstance(instanceInfo, domainId, instanceId, host);
        newInstances.incrementAndGet();
        byte[] responseAad = agentDomainService.responseAad(aad);
        httpResponse.send(cipher.encrypt(instanceId.getBytes(StandardCharsets.UTF_8), responseAad));
    }

    private void addRemoteInstance(InstanceInfo instanceInfo, String domainId, String instanceId, String host) {
        // 落表键必须与上面的查询键同为 AAD 绑定值：否则可用新 id 注册、体内自报他人 id 绕过 exists 检查
        instanceInfo.setDomain(domainId); // 由密钥选择确定
        instanceInfo.setId(instanceId);
        instanceInfo.setHost(host);
        registry.addRemoteInstance(instanceInfo);
        for (AppMeta appMeta : instanceInfo.getAppMetas()) {
            logger.info(String.format("registration, instance: %s, app: %s", instanceInfo.getId(), forLog(appMeta.getApp().code)));
        }
    }

    // 图标随报文上传、之后原样回传给客户端：解密只保证完整性，须在边界按应用侧同一上限校验。
    // 非法 Base64 或超限都只丢弃该图标并留痕，不因此拒绝整个实例注册
    private void sanitizeIcon(AppMeta appMeta) {
        String iconBase64 = appMeta.getApp().iconBase64;
        if (iconBase64 == null || iconBase64.isEmpty()) return;

        String appCode = forLog(appMeta.getApp().code);
        byte[] icon;
        try {
            icon = Base64.getDecoder().decode(iconBase64);
        } catch (IllegalArgumentException e) {
            logger.warn("app icon ignored, invalid base64: app=" + appCode);
            appMeta.getApp().iconBase64 = null;
            return;
        }
        if (icon.length > Constants.MAX_ICON_BYTES) {
            logger.warn("app icon ignored, exceeds " + Constants.MAX_ICON_BYTES + " bytes: app=" + appCode
                    + ", bytes=" + icon.length);
            appMeta.getApp().iconBase64 = null;
        }
    }

    // 反代/NAT 下 TCP 对端恒为代理地址：开启信任时改用 agent 自报地址
    private String resolveHost(String remoteHost, String advertisedHost) {
        if (advertisedHost == null || !trustAdvertisedHost) return remoteHost;

        String host = advertisedHost.trim();
        if (isSafeHost(host)) return host;

        logger.warn("illegal advertised host ignored: " + forLog(advertisedHost));
        return remoteHost;
    }

    // 该值会拼进下游 URL：只放行常规主机名/IPv4 字符，杜绝 user@host、路径与查询串注入（IPv6 请用主机名）
    private static boolean isSafeHost(String host) {
        if (host.isEmpty() || host.length() > 255) return false;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            boolean safe = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '-';
            if (!safe) return false;
        }
        return true;
    }

    private static boolean isInvalidToken(String token) {
        if (token == null || token.isEmpty() || token.length() > MAX_TOKEN_CHARS) return true;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            boolean safe = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.';
            if (!safe) return true;
        }
        return false;
    }

    // 参数来自不可信请求：截断并剔除控制字符，避免日志注入
    private static String forLog(String value) {
        if (value == null) return "null";
        String text = value.length() > 64 ? value.substring(0, 64) : value;
        return text.replaceAll("\\p{Cntrl}", "?");
    }

    // 注册请求被拒绝是正常结果分支：携带 HTTP 状态、指标 reason 与日志文本，由 handle 统一收口
    private static class RegistrationException extends RuntimeException {
        private final int status;
        private final String reason;

        RegistrationException(int status, String reason, String logMessage) {
            super(logMessage);
            this.status = status;
            this.reason = reason;
        }
    }
}
