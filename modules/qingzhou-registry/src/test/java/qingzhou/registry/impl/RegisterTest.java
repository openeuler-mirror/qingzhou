package qingzhou.registry.impl;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import qingzhou.crypto.EpochKeyRotatingCipher;
import qingzhou.crypto.impl.CryptoImpl;
import qingzhou.dto.RequestImpl;
import qingzhou.dto.meta.App;
import qingzhou.dto.meta.AppMeta;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.dto.meta.Model;
import qingzhou.http.client.HttpClient;
import qingzhou.http.client.Request;
import qingzhou.http.client.Response;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.json.Json;
import qingzhou.json.impl.JsonImpl;
import qingzhou.logger.Logger;
import qingzhou.registry.AgentDomainService;
import qingzhou.registry.Constants;
import qingzhou.registry.SelfInstanceId;

/**
 * 注册/续期链路：报文按 agent 侧的真实方式构造（首注册用域密钥、续期用每实例密钥），
 * 覆盖 AAD 绑定（域 + 实例 ID）与实例密钥派生，防止参数错位后链路整体 400 而测试缺位。
 */
public class RegisterTest {
    private static final String DOMAIN = "test-domain";
    private static final String REMOTE_HOST = "127.0.0.1";

    private Path instanceDir;
    private Json json;
    private AgentDomainService agentDomainService;
    private RegistryImpl registry;
    private Register register;

    @BeforeClass
    public void initCrypto() throws Exception {
        instanceDir = Files.createTempDirectory("qingzhou-register-test");
        Path conf = Files.createDirectories(instanceDir.resolve("conf"));
        // 全零密钥仅测试用：长度满足激活期的 256 位校验
        String key = Base64.getEncoder().encodeToString(new byte[32]);
        Files.write(conf.resolve("secret-key.properties"),
                ("agent-domain~" + DOMAIN + "=" + key + "\n").getBytes(StandardCharsets.UTF_8));

        CryptoImpl crypto = new CryptoImpl();
        crypto.init(Collections.singletonMap("qingzhou.instance", instanceDir.toString()));

        AgentDomainServiceImpl domainService = new AgentDomainServiceImpl();
        setField(domainService, "crypto", crypto);
        domainService.init(Collections.singletonMap("qingzhou.instance", instanceDir.toString()));
        agentDomainService = domainService;

        JsonImpl jsonImpl = new JsonImpl();
        jsonImpl.init();
        json = jsonImpl;
    }

    @AfterClass(alwaysRun = true)
    public void cleanUp() throws Exception {
        Files.deleteIfExists(instanceDir.resolve("conf").resolve("secret-key.properties"));
        Files.deleteIfExists(instanceDir.resolve("conf"));
        Files.deleteIfExists(instanceDir);
    }

    @BeforeMethod
    public void newRegistry() throws Exception {
        registry = new RegistryImpl();
        setField(registry, "logger", newLoggerStub()); // 注册落表即记日志，未激活的实例须补齐该协作者
        register = new Register();
        setField(register, "logger", newLoggerStub());
        setField(register, "registry", registry);
        setField(register, "json", json);
        setField(register, "agentDomainService", agentDomainService);
        setField(register, "monitor", new RegistrationMonitor());
    }

    @Test
    public void firstRegistration_registersInstanceWithClientProvidedId() throws Exception {
        InstanceInfo agentSide = newInstanceInfo();

        CapturedResponse response = handle(null, firstRegistrationBody(agentSide));

        Assert.assertEquals(response.status, 200);
        Assert.assertEquals(registeredInstanceId(response.body), agentSide.getId());
        InstanceInfo registered = registry.getRemoteInstance(agentSide.getId());
        Assert.assertNotNull(registered);
        Assert.assertEquals(registered.getId(), agentSide.getId());
        Assert.assertEquals(registered.getInstanceSecret(), agentSide.getInstanceSecret());
        Assert.assertEquals(registered.getDomain(), DOMAIN);
        Assert.assertEquals(registered.getHost(), REMOTE_HOST); // 未开启 trust_advertised_host：不采信自报地址
        Assert.assertEquals(registered.getContextPath(), agentSide.getContextPath());
        Assert.assertTrue(registered.getRefreshTime() > 0);
    }

    @Test
    public void firstRegistration_nonDefaultPayload_restoresOmittedMetadata() throws Exception {
        InstanceInfo agentSide = newInstanceInfo();
        AppMeta appMeta = new AppMeta();
        App app = new App();
        app.code = "sparse-app";
        app.icon = "icon.png";
        Model model = new Model();
        model.code = "sparse-model";
        model.order = 3;
        app.models.add(model);
        appMeta.setApp(app);
        agentSide.getAppMetas().add(appMeta);

        // 缺省字段不出现在报文里：体积优化一旦退化为全量输出，此断言先于体积回归告警
        String payload = json.toJsonNonDefault(agentSide);
        Assert.assertFalse(payload.contains("\"roles\""));
        Assert.assertTrue(payload.contains("\"icon\":\"icon.png\""));

        CapturedResponse response = handle(null, firstRegistrationBody(agentSide));

        Assert.assertEquals(response.status, 200);
        // 精简只减体积：缺省字段由中心按 DTO 初值补齐，非默认值须原样到达
        App registered = registry.getRemoteInstance(registeredInstanceId(response.body)).getAppMetas().get(0).getApp();
        Assert.assertEquals(registered.code, "sparse-app");
        Assert.assertEquals(registered.icon, "icon.png");
        Assert.assertEquals(registered.roles, "");
        Assert.assertEquals(registered.models.iterator().next().order, 3);
        Assert.assertEquals(registered.models.iterator().next().menu, "");
    }

    @Test
    public void firstRegistration_withoutContextPath_isRegisteredAsNoPrefix() throws Exception {
        // 报文缺省 contextPath：按无前缀处理，避免中心拼出 null 前缀
        String legacy = "{\"id\":\"" + UUID.randomUUID() + "\",\"instanceSecret\":\"" + UUID.randomUUID() + "\","
                + "\"host\":\"agent.local\",\"port\":7900,\"sslEnabled\":false,\"platformVersion\":\"test\",\"appMetas\":[]}";
        byte[] body = agentDomainService.getDomainCipher(DOMAIN).encrypt(legacy.getBytes(StandardCharsets.UTF_8),
                agentDomainService.aadForRegistry(DOMAIN, null));

        CapturedResponse response = handle(null, body);

        Assert.assertEquals(response.status, 200);
        Assert.assertEquals(registry.getRemoteInstance(registeredInstanceId(response.body)).getContextPath(), "");
    }

    @Test
    public void firstRegistration_withIllegalContextPath_isRejectedBeforeRegistration() throws Exception {
        for (String illegal : new String[]{"/a//b", "/../x", "/x?y", "/x#y", "/x%2fy", "/中文", "api/v1", "/x/", null}) {
            InstanceInfo agentSide = newInstanceInfo();
            agentSide.setContextPath(illegal);

            CapturedResponse response = handle(null, firstRegistrationBody(agentSide));

            // 该值直拼回连 URL：畸形前缀必须在落表前拒绝，否则中心被导向错误端点
            Assert.assertEquals(response.status, 400, "contextPath=" + illegal);
        }
        Assert.assertTrue(registry.getAllRemoteInstances().isEmpty());
    }

    @Test
    public void remoteInvoke_withContextPath_buildsPrefixedAgentUrl() throws Throwable {
        InstanceInfo agentSide = newInstanceInfo();
        agentSide.setContextPath("/api/v1");
        AppMeta appMeta = new AppMeta();
        App app = new App();
        app.code = "app-one";
        appMeta.setApp(app);
        agentSide.getAppMetas().add(appMeta);

        CapturedResponse response = handle(null, firstRegistrationBody(agentSide));
        Assert.assertEquals(response.status, 200);
        String instanceId = registeredInstanceId(response.body);

        AtomicReference<String> requestedUrl = new AtomicReference<>();
        setField(registry, "httpClient", httpClientStub(requestedUrl));
        setField(registry, "json", json);
        setField(registry, "agentDomainService", agentDomainService);

        registry.getRemoteApp(instanceId, "app-one").invokeApp(new RequestImpl());

        Assert.assertEquals(requestedUrl.get(),
                "http://" + REMOTE_HOST + ":7900/api/v1/agent" + Constants.REMOTE_INVOKE_URI);
    }

    @Test
    public void renewal_withInstanceKey_refreshesWithoutNewRegistration() throws Exception {
        InstanceInfo registered = registerNewInstance();
        long before = registered.getRefreshTime();
        Thread.sleep(50); // 大于 Windows 时钟粒度，避免两次刷新落在同一刻度上

        CapturedResponse response = handle(registered.getId(),
                renewalBody(registered.getId(), registered.getInstanceSecret()));

        Assert.assertEquals(response.status, 304);
        Assert.assertTrue(registered.getRefreshTime() > before);
        Assert.assertEquals(registry.getAllRemoteInstances().size(), 1);
    }

    @Test
    public void renewal_refreshesCallbackHostFromConnectionSource() throws Exception {
        InstanceInfo registered = registerNewInstance();
        Assert.assertEquals(registered.getHost(), REMOTE_HOST);

        // DHCP/NAT 重绑后源地址变化：续期须刷新回连地址，否则中心一直回连旧地址
        CapturedResponse response = handleFrom("10.0.0.9", registered.getId(),
                renewalBody(registered.getId(), registered.getInstanceSecret()));

        Assert.assertEquals(response.status, 304);
        Assert.assertEquals(registered.getHost(), "10.0.0.9");
    }

    @Test
    public void renewal_backfillsHomeFromRenewalPayload() throws Exception {
        InstanceInfo registered = registerNewInstance();
        Assert.assertEquals(registered.getHome(), "");

        // 首次注册时还没有的字段，续期报文带上后由中心补齐
        EpochKeyRotatingCipher cipher = agentDomainService.getInstanceCipher(DOMAIN, registered.getInstanceSecret());
        byte[] body = cipher.encrypt(("{\"id\":\"" + registered.getId() + "\",\"home\":\"/opt/qingzhou/instances/center\"}")
                .getBytes(StandardCharsets.UTF_8), agentDomainService.aadForRegistry(DOMAIN, registered.getId()));

        Assert.assertEquals(handle(registered.getId(), body).status, 304);
        Assert.assertEquals(registered.getHome(), "/opt/qingzhou/instances/center");
    }

    @Test
    public void renewal_withTrustedAdvertisedHost_keepsRegisteredHost() throws Exception {
        register.start(Collections.singletonMap("trust_advertised_host", "true"));
        InstanceInfo agentSide = newInstanceInfo(); // 自报地址 agent.local
        Assert.assertEquals(handle(null, firstRegistrationBody(agentSide)).status, 200);
        InstanceInfo registered = registry.getRemoteInstance(agentSide.getId());
        Assert.assertEquals(registered.getHost(), "agent.local");

        // 信任自报地址时 TCP 对端恒为代理地址：续期不得用连接源覆盖注册值
        CapturedResponse response = handleFrom("10.0.0.9", registered.getId(),
                renewalBody(registered.getId(), registered.getInstanceSecret()));

        Assert.assertEquals(response.status, 304);
        Assert.assertEquals(registered.getHost(), "agent.local");
    }

    @Test
    public void renewal_withTamperedInstanceId_isRejected() throws Exception {
        InstanceInfo registered = registerNewInstance();

        // AAD 绑定 instanceId：报文对原实例有效，改写 URL 中的实例 ID 后即认证失败
        CapturedResponse response = handle("another-instance",
                renewalBody(registered.getId(), registered.getInstanceSecret()));

        Assert.assertEquals(response.status, 400);
        Assert.assertNull(registry.getRemoteInstance("another-instance"));
    }

    @Test
    public void renewal_withIllegalInstanceId_isRejectedAtBoundary() throws Exception {
        String illegalId = "../" + new String(new char[200]).replace('\0', 'a');
        byte[] body = agentDomainService.getDomainCipher(DOMAIN).encrypt(
                json.toJson(newInstanceInfo()).getBytes(StandardCharsets.UTF_8),
                agentDomainService.aadForRegistry(DOMAIN, illegalId));

        CapturedResponse response = handle(illegalId, body);

        // 该值同时用作注册表键与 AAD 上下文：边界层须在解密与落表前拒绝
        Assert.assertEquals(response.status, 400);
        Assert.assertTrue(registry.getAllRemoteInstances().isEmpty());
    }

    @Test
    public void firstRegistration_withIllegalAppMeta_isRejectedBeforeRegistration() throws Exception {
        InstanceInfo agentSide = newInstanceInfo();
        agentSide.getAppMetas().add(new AppMeta()); // app 为 null 的应用元数据

        CapturedResponse response = handle(null, firstRegistrationBody(agentSide));

        // 畸形元数据不得落表：否则实例一旦注册，远端路由将持续 NPE
        Assert.assertEquals(response.status, 400);
        Assert.assertTrue(registry.getAllRemoteInstances().isEmpty());
    }

    @Test
    public void firstRegistration_withoutId_isRejectedBeforeRegistration() throws Exception {
        InstanceInfo agentSide = newInstanceInfo();
        agentSide.setId(null); // 缺省值不进入报文，中心按缺失拒绝

        CapturedResponse response = handle(null, firstRegistrationBody(agentSide));

        Assert.assertEquals(response.status, 400);
        Assert.assertTrue(registry.getAllRemoteInstances().isEmpty());
    }

    @Test
    public void firstRegistration_withExistingIdOnDifferentPort_isRejected() throws Exception {
        InstanceInfo first = newInstanceInfo();
        Assert.assertEquals(handle(null, firstRegistrationBody(first)).status, 200);

        InstanceInfo second = newInstanceInfo();
        second.setId(first.getId()); // 抢占他人 id
        second.setPort(7901);

        CapturedResponse response = handle(null, firstRegistrationBody(second));

        Assert.assertEquals(response.status, 400);
        Assert.assertEquals(registry.getAllRemoteInstances().size(), 1);
        Assert.assertEquals(registry.getRemoteInstance(first.getId()).getPort(), first.getPort());
    }

    @Test
    public void firstRegistration_withSameIdSameHostPort_replacesExisting() throws Exception {
        InstanceInfo first = newInstanceInfo();
        Assert.assertEquals(handle(null, firstRegistrationBody(first)).status, 200);

        InstanceInfo second = newInstanceInfo();
        second.setId(first.getId());
        second.setPort(first.getPort()); // 应用变更轮换密钥，但实例身份不变
        second.setInstanceSecret(UUID.randomUUID().toString());

        CapturedResponse response = handle(null, firstRegistrationBody(second));

        Assert.assertEquals(response.status, 200);
        Assert.assertEquals(registry.getAllRemoteInstances().size(), 1);
        Assert.assertEquals(registry.getRemoteInstance(first.getId()).getInstanceSecret(), second.getInstanceSecret());
    }

    @Test
    public void selfRegistration_fullRegistration_staysOutOfRemoteTable() throws Exception {
        InstanceInfo agentSide = newInstanceInfo();
        agentSide.setId(SelfInstanceId.id()); // 进程自生成的真实自身份

        CapturedResponse response = handle(null, firstRegistrationBody(agentSide));

        Assert.assertEquals(response.status, 200);
        Assert.assertEquals(registeredInstanceId(response.body), agentSide.getId());
        // 本机实例以本地视图对外，不落远程表，否则同一实例与其应用都会重复出现
        Assert.assertNull(registry.getRemoteInstance(agentSide.getId()));
        Assert.assertTrue(registry.getAllRemoteInstances().isEmpty());
    }

    @Test
    public void selfRegistration_renewal_returns304WithoutRemoteEntry() throws Exception {
        String selfId = SelfInstanceId.id();

        // 自续期在解密前短路：无需每实例密钥，也不得产生远程条目
        CapturedResponse response = handle(selfId, renewalBody(selfId, UUID.randomUUID().toString()));

        Assert.assertEquals(response.status, 304);
        Assert.assertTrue(registry.getAllRemoteInstances().isEmpty());
    }

    @Test
    public void selfRegistration_differentRemoteId_stillRegisters() throws Exception {
        InstanceInfo remote = newInstanceInfo(); // 随机 id 必不同于进程自身份

        CapturedResponse response = handle(null, firstRegistrationBody(remote));

        // 精确身份匹配不得误伤远端注册
        Assert.assertEquals(response.status, 200);
        Assert.assertNotNull(registry.getRemoteInstance(remote.getId()));
        Assert.assertEquals(registry.getAllRemoteInstances().size(), 1);
    }

    private InstanceInfo registerNewInstance() throws Exception {
        CapturedResponse response = handle(null, firstRegistrationBody(newInstanceInfo()));
        Assert.assertEquals(response.status, 200);
        return registry.getRemoteInstance(registeredInstanceId(response.body));
    }

    private CapturedResponse handle(String instanceId, byte[] body) throws Exception {
        return handleFrom(REMOTE_HOST, instanceId, body);
    }

    private CapturedResponse handleFrom(String remoteHost, String instanceId, byte[] body) throws Exception {
        CapturedResponse response = new CapturedResponse();
        register.handle(request(remoteHost, instanceId, body), response);
        return response;
    }

    // agent 首注册：域密钥加密，AAD 无实例 ID；报文按 DTO 初值精简，与 annotation.json 同一规则
    private byte[] firstRegistrationBody(InstanceInfo instanceInfo) throws Exception {
        return agentDomainService.getDomainCipher(DOMAIN).encrypt(
                json.toJsonNonDefault(instanceInfo).getBytes(StandardCharsets.UTF_8),
                agentDomainService.aadForRegistry(DOMAIN, null));
    }

    // agent 续期：每实例密钥加密，AAD 绑定实例 ID
    private byte[] renewalBody(String instanceId, String instanceSecret) throws Exception {
        EpochKeyRotatingCipher cipher = agentDomainService.getInstanceCipher(DOMAIN, instanceSecret);
        return cipher.encrypt(("{\"id\":\"" + instanceId + "\"}").getBytes(StandardCharsets.UTF_8),
                agentDomainService.aadForRegistry(DOMAIN, instanceId));
    }

    private String registeredInstanceId(byte[] responseBody) throws Exception {
        byte[] instanceId = agentDomainService.getDomainCipher(DOMAIN).decrypt(responseBody,
                agentDomainService.responseAad(agentDomainService.aadForRegistry(DOMAIN, null)));
        return new String(instanceId, StandardCharsets.UTF_8);
    }

    private static HttpRequest request(String remoteHost, String instanceId, byte[] body) {
        Map<String, String> parameters = new HashMap<>();
        parameters.put(Constants.REMOTE_PARAMETER_DOMAIN_ID, DOMAIN);
        if (instanceId != null) parameters.put(Constants.REMOTE_PARAMETER_INSTANCE_ID, instanceId);

        return (HttpRequest) Proxy.newProxyInstance(RegisterTest.class.getClassLoader(),
                new Class<?>[]{HttpRequest.class}, (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getParameter".equals(name)) return parameters.get((String) args[0]);
                    if ("getBody".equals(name)) return body;
                    if ("getRemoteHost".equals(name)) return remoteHost;
                    return method.getReturnType() == boolean.class ? Boolean.FALSE : null;
                });
    }

    private static InstanceInfo newInstanceInfo() {
        InstanceInfo instanceInfo = new InstanceInfo();
        instanceInfo.setId(UUID.randomUUID().toString());
        instanceInfo.setInstanceSecret(UUID.randomUUID().toString());
        instanceInfo.setHost("agent.local");
        instanceInfo.setPort(7900);
        instanceInfo.setContextPath("/qingzhou");
        instanceInfo.setPlatformVersion("test");
        return instanceInfo;
    }

    // 捕获出站 URL：仅注入 @Reference 协作者，业务路径与生产一致
    private static HttpClient httpClientStub(AtomicReference<String> requestedUrl) {
        Request requestStub = (Request) Proxy.newProxyInstance(RegisterTest.class.getClassLoader(),
                new Class<?>[]{Request.class},
                (proxy, method, args) -> method.getReturnType() == Request.class ? proxy : null);
        Response responseStub = (Response) Proxy.newProxyInstance(RegisterTest.class.getClassLoader(),
                new Class<?>[]{Response.class},
                (proxy, method, args) -> "getStatus".equals(method.getName()) ? 200 : null);
        return (HttpClient) Proxy.newProxyInstance(RegisterTest.class.getClassLoader(),
                new Class<?>[]{HttpClient.class}, (proxy, method, args) -> {
                    if ("buildRequest".equals(method.getName())) {
                        requestedUrl.set((String) args[0]);
                        return requestStub;
                    }
                    if ("send".equals(method.getName())) return responseStub;
                    return null;
                });
    }

    private static Logger newLoggerStub() {
        return (Logger) Proxy.newProxyInstance(RegisterTest.class.getClassLoader(),
                new Class<?>[]{Logger.class},
                (proxy, method, args) -> method.getReturnType() == boolean.class ? Boolean.FALSE : null);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static final class CapturedResponse implements HttpResponse {
        private int status;
        private byte[] body;

        @Override
        public HttpResponse status(int status) {
            this.status = status;
            return this;
        }

        @Override
        public HttpResponse header(String name, String value) {
            return this;
        }

        @Override
        public HttpResponse addHeader(String name, String value) {
            return this;
        }

        @Override
        public HttpResponse contentType(String value) {
            return this;
        }

        @Override
        public HttpResponse contentTypeJsonUtf8() {
            return this;
        }

        @Override
        public HttpResponse send(String bodyAsUtf8) {
            return send(bodyAsUtf8.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public HttpResponse send(byte[] body) {
            this.body = body;
            if (status == 0) status = 200; // 与框架一致：未显式设置状态码时按 200 成功响应
            return this;
        }

        @Override
        public HttpResponse async() {
            return this;
        }

        @Override
        public void finish() {
        }

        @Override
        public void redirect(String url) {
        }
    }
}
