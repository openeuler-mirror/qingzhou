package qingzhou.agent;

import java.io.IOException;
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
import qingzhou.registry.AppStubLocal;
import qingzhou.registry.Registry;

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
    // 反代/NAT 部署下本实例的对外可达地址：未配置则由 registry 按连接源地址推断
    private String advertisedHost;
    // 实例身份标识：首次构建后保持稳定，应用变更、重注册、中心重启都不改变
    private String instanceId;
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
    }

    InstanceInfo getCachedInstance() {
        if (cachedInstanceInfo == null) return null;
        return cachedInstanceInfo.instanceInfo;
    }

    void reCacheInstanceInfo() throws Exception {
        String contextPath = httpServer.getContextPath();
        InstanceInfo instanceInfo = new InstanceInfo();
        // 实例身份标识：首次构建后保持稳定，中心以它作注册表键与 AAD 上下文；
        // 每实例密钥仍随重注册轮换，仅真实实例可凭新密钥刷新自身
        if (instanceId == null) {
            instanceId = UUID.randomUUID().toString();
        }
        instanceInfo.setId(instanceId);
        // 每实例独立密钥：与实例同生命周期，仅存内存并随首次注册上报；用于派生每实例密钥
        // （registry→agent 报文加密 + 心跳续期认证），仅真实实例可凭它刷新自身
        instanceInfo.setInstanceSecret(UUID.randomUUID().toString());
        instanceInfo.setHost(advertisedHost);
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
