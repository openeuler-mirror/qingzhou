package qingzhou.registry.impl;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import org.osgi.service.component.annotations.*;
import qingzhou.common.*;
import qingzhou.crypto.EpochKeyRotatingCipher;
import qingzhou.dto.meta.AppMeta;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.http.server.*;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.registry.*;

@Component(configurationPid = "qingzhou-registry", configurationPolicy = ConfigurationPolicy.REQUIRE,
        property = {
                HttpHandler.HANDLE_PATH + "=" + Constants.REMOTE_REGISTER_URI,
                HttpHandler.HANDLE_NO_AUTH + "=true",
                HttpHandler.HANDLE_METHODS + "=POST"},
        service = HttpHandler.class)
public class Register implements HttpHandler {
    // 注册报文上限：需容纳全部应用的 models/fields/actions/menus/i18ns 元数据与图标 base64（单图标 64KB，约 87KB/应用），
    // 取 5MB 兜底解析前内存消耗；超限直接 413，不截断报文
    private static final int MAX_REGISTER_BODY = 5 * 1024 * 1024;
    // 实例 ID 与实例密钥都是契约级令牌（分别作注册表键/AAD 上下文、每实例密钥派生输入）：限定安全字符集与长度
    private static final int MAX_TOKEN_CHARS = 128;
    // 注册表容量兜底：持有域密钥即可注册任意多伪实例，而单实例元数据最大 1MB
    private static final int MAX_REMOTE_INSTANCES = 1000;
    // 入日志字段上限：自报的实例 id/域名/应用编码已受报文长度约束，再截断一道防单条日志被撑大
    private static final int MAX_LOGGED_FIELD_CHARS = 64;

    @Reference
    private Logger logger;
    @Reference
    private Registry registry;
    @Reference
    private Json json;
    @Reference
    private AgentDomainService agentDomainService;
    @Reference
    private RegistrationMonitor monitor;

    // 是否采信 agent 自报地址：仅反代/NAT 部署需要，默认关闭以免域内成员把流量导向任意地址
    private boolean trustAdvertisedHost;

    @Activate
    public void start(Map<String, String> config) {
        trustAdvertisedHost = new Configs(config).getOrDefault("trust_advertised_host", false);
    }

    @Override
    public void handle(HttpRequest httpRequest, HttpResponse httpResponse) {
        try {
            handleRegistration(httpRequest, httpResponse);
        } catch (RegistrationException e) {
            logger.warn(e.getMessage());
            monitor.reject(e.reason);
            httpResponse.status(e.status);
        } catch (Exception e) {
            // 兜底仅剩内部错误（落表/加密/发送）：解密、解析、参数校验均以 RegistrationException 在 400 收敛
            logger.error("failed to finalize registration", e);
            monitor.reject("internal");
            httpResponse.status(500);
        }
    }

    private void handleRegistration(HttpRequest httpRequest, HttpResponse httpResponse) throws Exception {
        byte[] requestBody = requireBody(httpRequest);
        String domainId = requireDomain(httpRequest);

        // 无 instanceId 时为新实例，有则为续期。该值同时用作注册表键与 AAD 上下文，须在边界层校验
        String renewInstanceId = httpRequest.getParameter(Constants.REMOTE_PARAMETER_INSTANCE_ID);
        if (renewInstanceId != null && isInvalidToken(renewInstanceId)) {
            throw new RegistrationException(400, "illegal_instance_id",
                    "illegal instance id: " + Logs.sanitize(renewInstanceId, MAX_LOGGED_FIELD_CHARS));
        }
        // 本机实例自身的续期：它不在远程表里，直接按续期成功应答；否则会落到域密钥解密续期报文而必然失败，
        // 让 agent 每轮补发完整注册
        if (SelfInstanceId.matches(renewInstanceId)) {
            httpResponse.status(304);
            return;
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
            // 续期顺带刷新回连地址：agent 侧 IP 变化（DHCP/NAT 重绑）不触发重注册，
            // 不刷新则中心一直回连旧地址。信任自报地址时保持注册值，续期报文不携带自报地址
            if (!trustAdvertisedHost) {
                exists.setHost(httpRequest.getRemoteHost());
            }
            refreshRuntimeInfo(exists, parseInstance(requestData));
            exists.refreshTime();
            monitor.recordRenewed();
            httpResponse.status(304);
            return;
        }

        InstanceInfo instanceInfo = parseInstance(requestData);
        String instanceId = instanceInfo.getId();
        if (!SelfInstanceId.matches(instanceId)) { // 本机实例自身：中心侧以本地实例视图对外，不落远程表，否则同一实例与其应用都会重复出现
            validateInstance(instanceInfo);
            register(instanceInfo, domainId, httpRequest);
        }
        byte[] responseAad = agentDomainService.responseAad(aad);
        httpResponse.send(cipher.encrypt(instanceId.getBytes(StandardCharsets.UTF_8), responseAad));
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
            throw new RegistrationException(400, "illegal_domain",
                    "illegal agent-domain: " + Logs.sanitize(domainId, MAX_LOGGED_FIELD_CHARS));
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

    // 续期报文顺带上报进程、JVM 与实例目录：只更新非空值，旧版本 agent 的续期报文不带这些字段，中心保持已有值
    private static void refreshRuntimeInfo(InstanceInfo exists, InstanceInfo renewed) {
        if (renewed.getPid() > 0) exists.setPid(renewed.getPid());
        if (isNotEmpty(renewed.getJvmVendor())) exists.setJvmVendor(renewed.getJvmVendor());
        if (isNotEmpty(renewed.getJvmVersion())) exists.setJvmVersion(renewed.getJvmVersion());
        if (isNotEmpty(renewed.getJavaHome())) exists.setJavaHome(renewed.getJavaHome());
        if (isNotEmpty(renewed.getHome())) exists.setHome(renewed.getHome());
    }

    private static boolean isNotEmpty(String value) {
        return value != null && !value.isEmpty();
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
    private void register(InstanceInfo instanceInfo, String domainId, HttpRequest httpRequest) throws Exception {
        String instanceId = instanceInfo.getId();
        String host = resolveHost(httpRequest.getRemoteHost(), instanceInfo.getHost());
        InstanceInfo existingById = registry.getRemoteInstance(instanceId);
        boolean sameInstance = existingById != null
                && domainId.equals(existingById.getDomain())
                && host.equals(existingById.getHost())
                && instanceInfo.getPort() == existingById.getPort();
        if (existingById != null && !sameInstance) {
            throw new RegistrationException(400, "id_conflict",
                    "instance id conflict: " + Logs.sanitize(instanceId, MAX_LOGGED_FIELD_CHARS));
        }
        if (existingById == null && registry.getAllRemoteInstances().size() >= MAX_REMOTE_INSTANCES) {
            throw new RegistrationException(503, "quota_exceeded", "remote instance quota exceeded: " + MAX_REMOTE_INSTANCES);
        }

        // 先落表再响应：响应丢失仅让 agent 下一周期重注册（旧条目按超时淘汰）；
        // 反之若先响应，落表失败会让 agent 在下一周期内处于"自认为已注册"的错误状态
        addRemoteInstance(instanceInfo, domainId, instanceId, host);
        monitor.recordNew();
    }

    private void addRemoteInstance(InstanceInfo instanceInfo, String domainId, String instanceId, String host) {
        // 落表键必须与上面的查询键同为 AAD 绑定值：否则可用新 id 注册、体内自报他人 id 绕过 exists 检查
        instanceInfo.setDomain(domainId); // 由密钥选择确定
        instanceInfo.setId(instanceId);
        instanceInfo.setHost(host);
        registry.addRemoteInstance(instanceInfo);
    }

    // 图标随报文上传、之后原样回传给客户端：解密只保证完整性，须在边界按应用侧同一上限校验。
    // 非法 Base64 或超限都只丢弃该图标并留痕，不因此拒绝整个实例注册
    private void sanitizeIcon(AppMeta appMeta) {
        String iconBase64 = appMeta.getApp().iconBase64;
        if (iconBase64 == null || iconBase64.isEmpty()) return;

        String appCode = Logs.sanitize(appMeta.getApp().code, MAX_LOGGED_FIELD_CHARS);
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

        logger.warn("illegal advertised host ignored: " + Logs.sanitize(advertisedHost, MAX_LOGGED_FIELD_CHARS));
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
