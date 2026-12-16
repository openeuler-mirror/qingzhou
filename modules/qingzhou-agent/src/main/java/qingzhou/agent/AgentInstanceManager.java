package qingzhou.agent;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.*;

import org.osgi.service.cm.ConfigurationAdmin;
import org.osgi.service.component.annotations.*;
import qingzhou.api.AppContext;
import qingzhou.crypto.Crypto;
import qingzhou.crypto.MessageDigest;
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
        String contextPath = httpServer.getContextPath();
        InstanceInfo instanceInfo = new InstanceInfo();
        // 实例编号取自 SelfInstanceId（进程内自生成、稳定），中心以它作注册表键与 AAD 上下文；
        // 每实例密钥仍随重注册轮换，仅真实实例可凭新密钥刷新自身
        instanceInfo.setId(SelfInstanceId.id());
        // 每实例独立密钥：与实例同生命周期，仅存内存并随首次注册上报；用于派生每实例密钥
        // （registry→agent 报文加密 + 心跳续期认证），仅真实实例可凭它刷新自身
        instanceInfo.setInstanceSecret(UUID.randomUUID().toString());
        instanceInfo.setHost(advertisedHost != null && !advertisedHost.trim().isEmpty() ? advertisedHost : fallbackHost);
        // 实例版本
        instanceInfo.setPlatformVersion(qzVersion);
        // 实例端口
        instanceInfo.setPort(serverPort);
        instanceInfo.setSslEnabled(serverSslEnabled);
        instanceInfo.setContextPath(contextPath);
        // 实例部署的应用（按 appCode 排序，保证注册报文与指纹比对的稳定性）
        List<AppMeta> appMetas = currentAppMetas();
        instanceInfo.getAppMetas().addAll(appMetas);
        // 初始化系统信息
        instanceInfo.fillSystemInfo();

        cachedInstanceInfo = new CachedInstanceInfo(instanceInfo, fingerprints(appMetas), contextPath);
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

        // 按内容比较而非引用：AppMeta 的默认值等字段可能被就地修改而引用不变
        // 前缀变更也须重注册：续期报文只带 id，中心无从得知新的回连路径
        return !fingerprints(currentAppMetas()).equals(cachedInstanceInfo.fingerprints)
                || !httpServer.getContextPath().equals(cachedInstanceInfo.contextPath);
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
    private List<String> fingerprints(List<AppMeta> appMetas) throws Exception {
        MessageDigest digest = crypto.getMessageDigest();
        List<String> fingerprints = new ArrayList<>(appMetas.size());
        for (AppMeta appMeta : appMetas) {
            fingerprints.add(digest.md5(json.toJson(appMeta)));
        }
        return fingerprints;
    }

    private static class CachedInstanceInfo {
        final InstanceInfo instanceInfo;
        final List<String> fingerprints;
        final String contextPath;

        CachedInstanceInfo(InstanceInfo instanceInfo, List<String> fingerprints, String contextPath) {
            this.instanceInfo = instanceInfo;
            this.fingerprints = fingerprints;
            this.contextPath = contextPath;
        }
    }
}
