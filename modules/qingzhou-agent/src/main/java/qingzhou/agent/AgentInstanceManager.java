package qingzhou.agent;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.*;

import org.osgi.service.cm.ConfigurationAdmin;
import org.osgi.service.component.annotations.*;
import qingzhou.api.AppContext;
import qingzhou.crypto.Crypto;
import qingzhou.dto.meta.AppMeta;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.http.server.HttpServer;
import qingzhou.json.Json;
import qingzhou.registry.*;

@Component(configurationPid = "qingzhou-agent", configurationPolicy = ConfigurationPolicy.REQUIRE,
        service = AgentInstanceManager.class)
public class AgentInstanceManager {
    @Reference
    private ConfigurationAdmin configAdmin;
    @Reference
    private Registry registry;
    @Reference
    private Json json;
    @Reference
    private HttpServer httpServer;
    @Reference
    private Crypto crypto;

    private String qzVersion;
    // 反代/NAT 部署下本实例的对外可达地址：未配置时回退服务绑定地址，再缺省由 registry 按连接源地址推断
    private String advertisedHost;
    // advertised_host 未配置时的自报回连地址：绑定地址解析后排除通配/回环/不可解析，激活期判定一次
    private String fallbackHost;
    private int serverPort;
    private boolean serverSslEnabled;

    private volatile CachedInstanceInfo cachedInstanceInfo;
    // 本进程的系统信息（系统、CPU、内存、JVM、实例目录）：进程内不变，只读取一次
    private volatile InstanceInfo systemInfo;

    @Activate
    public void start(Map<String, String> config) throws IOException {
        qzVersion = config.get("qingzhou.version"); // 缓存，防止系统参数被应用覆盖
        advertisedHost = config.get("advertised_host");

        Dictionary<String, Object> httpServerConfig = configAdmin.getConfiguration("qingzhou-http-server", null).getProperties();
        if (httpServerConfig == null) { // 端口是注册与回连的必需项：缺失须快速失败并指明配置项
            throw new IllegalStateException("missing configuration: qingzhou-http-server");
        }
        serverPort = Integer.parseInt(String.valueOf(httpServerConfig.get("port")));
        serverSslEnabled = Boolean.parseBoolean(String.valueOf(httpServerConfig.get("ssl_enabled")));
        // 不重复声明绑定缺省值：未配置时由 HttpServerImpl 按其缺省绑定，此处不回退上报
        Object host = httpServerConfig.get("host");
        fallbackHost = resolveFallbackHost(host == null ? null : String.valueOf(host).trim());
    }

    InstanceInfo getCachedInstance() {
        if (cachedInstanceInfo == null) return null;
        return cachedInstanceInfo.instanceInfo;
    }

    void reCacheInstanceInfo() throws Exception {
        InstanceInfo instanceInfo = buildInstanceInfo();
        String fingerprint = fingerprintOf(instanceInfo);
        // 每实例独立密钥：与实例同生命周期，仅存内存并随首次注册上报；用于派生每实例密钥
        // （registry→agent 报文加密 + 心跳续期认证），仅真实实例可凭它刷新自身。每次重新注册随机生成，不参与变更检测
        instanceInfo.setInstanceSecret(UUID.randomUUID().toString());
        cachedInstanceInfo = new CachedInstanceInfo(instanceInfo, fingerprint);
    }

    // 按当前配置、本地应用与系统信息组装实例信息：不含每实例密钥，注册报文与变更检测都用它
    private InstanceInfo buildInstanceInfo() throws Exception {
        String contextPath = httpServer.getContextPath();
        InstanceInfo instanceInfo = new InstanceInfo();
        // 实例编号取自 SelfInstanceId（进程内自生成、稳定），中心以它作注册表键与 AAD 上下文；
        // 每实例密钥仍随重注册轮换，仅真实实例可凭新密钥刷新自身
        instanceInfo.setId(SelfInstanceId.id());
        instanceInfo.setHost(advertisedHost != null && !advertisedHost.trim().isEmpty() ? advertisedHost : fallbackHost);
        // 实例版本
        instanceInfo.setPlatformVersion(qzVersion);
        // 实例端口
        instanceInfo.setPort(serverPort);
        instanceInfo.setSslEnabled(serverSslEnabled);
        instanceInfo.setContextPath(contextPath);
        // 实例部署的应用（按 appCode 排序，保证注册报文与指纹比对的稳定性）
        instanceInfo.getAppMetas().addAll(currentAppMetas());
        // 系统信息只读取一次，之后直接复用
        if (systemInfo == null) {
            InstanceInfo info = new InstanceInfo();
            info.fillSystemInfo();
            systemInfo = info;
        }
        instanceInfo.copySystemInfo(systemInfo);
        return instanceInfo;
    }

    // 按解析后的地址属性判定而非字符串枚举："0"、hosts 别名等通配/回环变体枚举覆盖不全（实测 "0" 解析为通配）。
    // 通配不可路由、回环会诱导中心回连自身、解析失败中心同样无法回连——均不上报，由中心按连接源推断
    private static String resolveFallbackHost(String host) {
        if (host == null || host.isEmpty()) return null;
        try {
            InetAddress address = InetAddress.getByName(host);
            return address.isAnyLocalAddress() || address.isLoopbackAddress() ? null : host;
        } catch (UnknownHostException e) {
            return null; // 外部配置不合法按无结果处理：此种绑定本身也无法监听，仅保证不上报不可达地址
        }
    }

    boolean instanceChanged() throws Exception {
        if (cachedInstanceInfo == null) return true;

        // 按内容比较而非引用：AppMeta 的默认值等字段可能被就地修改而引用不变。
        // 指纹覆盖整份实例信息：应用、地址、端口、访问前缀等任何一项变化都会触发重新注册，
        // 中心随之拿到新的回连路径与元数据
        return !fingerprintOf(buildInstanceInfo()).equals(cachedInstanceInfo.fingerprint);
    }

    // 以 appCode 排序收集本地应用：注册报文、实例 ID 与指纹的稳定性由此保证
    private List<AppMeta> currentAppMetas() {
        List<AppMeta> appMetas = new ArrayList<>();
        for (String appCode : registry.getAllLocalApps()) {
            AppStubLocal stub = registry.getLocalApp(appCode);
            // 刷新探测型应用的状态：状态变化会改变下方计算的指纹，从而触发重新注册，中心随之拿到新状态
            AppContext appContext = stub.getAppContext();
            stub.getAppMeta().getApp().detectedPid = appContext.getDetectedPid();
            appMetas.add(stub.getAppMeta());
        }
        appMetas.sort(Comparator.comparing(appMeta -> appMeta.getApp().code));
        return appMetas;
    }

    // 指纹必须覆盖全部元数据，包括图标：剔除图标会让“只改图标”的应用包更新不触发重新注册，
    // 中心一直沿用旧图标。也不要为省序列化去临时改动共享的 AppMeta——那是注册在册的对象，
    // 并发请求（如 /icon）会读到被清空的值。
    // 序列化仍逐次执行，但只保留定长摘要：整份元数据（含 base64 图标）不再随缓存常驻两份。
    // 用 MD5 而非 SHA-256：此处只做变更检测、不做信任判定，JDK 8 上 SHA-256 无指令加速，实测比序列化本身还慢
    private String fingerprintOf(InstanceInfo instanceInfo) throws Exception {
        return crypto.getMessageDigest().md5(json.toJson(instanceInfo));
    }

    private static class CachedInstanceInfo {
        final InstanceInfo instanceInfo;
        final String fingerprint;

        CachedInstanceInfo(InstanceInfo instanceInfo, String fingerprint) {
            this.instanceInfo = instanceInfo;
            this.fingerprint = fingerprint;
        }
    }
}
