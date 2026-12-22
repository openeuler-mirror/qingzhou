package qingzhou.registry.impl;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import org.osgi.service.cm.ConfigurationAdmin;
import org.osgi.service.component.annotations.*;
import qingzhou.common.Logs;
import qingzhou.dto.meta.AppMeta;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.http.client.HttpClient;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;
import qingzhou.registry.*;
import qingzhou.registry.web.Invoke;

@Component(configurationPid = "qingzhou-registry", configurationPolicy = ConfigurationPolicy.REQUIRE,
        property = MetricProvider.PROVIDER_ID + "=" + Constants.METRIC_PROVIDER_ID)
public class RegistryImpl implements Registry, MetricProvider {
    @Reference
    private ConfigurationAdmin configAdmin;
    @Reference
    Logger logger;
    @Reference
    Json json;
    @Reference
    HttpClient httpClient;
    @Reference
    AgentDomainService agentDomainService;

    Path uploadBase;
    private String qzVersion;
    private InstanceInfo localInstanceInfo;
    // 本地实例懒加载锁：私有命名锁，不用 this（公开对象监视器），避免外部 synchronized 本实例干扰懒加载
    private final Object localInstanceLock = new Object();
    // 单调递增的数据版本：用计数器而非毫秒墙钟，避免同一毫秒内的多次变更互相覆盖
    private final AtomicLong registryDataVersion = new AtomicLong(System.currentTimeMillis());

    private final Map<String, AppStubLocal> localApps = Collections.synchronizedMap(new LinkedHashMap<>());

    private final Map<String, InstanceInfo> remoteInstances = Collections.synchronizedMap(new LinkedHashMap<>());

    // 最近下线的实例：键为主机:端口。实例信息原样保留（含应用元数据与密钥），供实例中心展示与离线操作复用；访问须对该对象加锁
    private final LinkedHashMap<String, InstanceInfo> offlineInstances = new LinkedHashMap<>();

    @Activate
    public void start(Map<String, String> config) {
        qzVersion = config.get("qingzhou.version"); // 缓存，防止系统参数被应用覆盖
        uploadBase = Paths.get(config.get("qingzhou.instance"), "temp", Invoke.UPLOAD_TEMP_NAME);
    }

    @Reference(policy = ReferencePolicy.DYNAMIC, cardinality = ReferenceCardinality.MULTIPLE)
    public void bindApp(AppStubLocal appStub) {
        String appCode = bindApp0(appStub);
        logger.info("bind app: " + appCode);
        registryDataVersion.incrementAndGet();
    }

    private String bindApp0(AppStubLocal appStub) {
        AppMeta appMeta = appStub.getAppMeta();
        String appCode = appMeta.getApp().code;
        localApps.put(appCode, appStub);
        return appCode;
    }

    /**
     * OSGI 调用规则：如果没有指定 @Reference.unbind 方法名，那默认最终要求是 “ un + bind 方法名字”
     * The name of the unbind method is created from the name of the @Reference
     * annotated method.
     * If the name of the annotated method begins with bind, set or add,
     * that prefix is replaced with unbind, unset or remove,
     * respectively, to create the name candidate for the unbind method.
     * Otherwise, un is prefixed to the name of the annotated method to create the
     * name candidate for the unbind method.
     */
    public void unbindApp(AppStubLocal appStub) {
        String appCode = unbindApp0(appStub);
        logger.info("unbind app: " + appCode);
        registryDataVersion.incrementAndGet();
    }

    private String unbindApp0(AppStubLocal appStub) {
        AppMeta appMeta = appStub.getAppMeta();
        String appCode = appMeta.getApp().code;
        // 两参 remove：动态重绑时同 code 的新服务可能已覆盖，仅当仍是本服务时才移除
        localApps.remove(appCode, appStub);
        return appCode;
    }

    @Override
    public long getRegistryDataVersion() {
        return registryDataVersion.get();
    }

    @Override
    public AppStub getAppStub(String instanceId, String appCode) {
        if (instanceId == null) {
            return null;
        }
        if (instanceId.equals(Constants.LOCAL_INSTANCE_ID)) {
            return getLocalApp(appCode);
        } else {
            return getRemoteApp(instanceId, appCode);
        }
    }

    @Override
    public InstanceInfo getLocalInstance() {
        synchronized (localInstanceLock) {
            if (localInstanceInfo == null) {
                localInstanceInfo = new InstanceInfo() {
                    @Override
                    public List<AppMeta> getAppMetas() {
                        // synchronizedMap 的集合视图遍历须持锁，否则应用动态上下线时会抛 ConcurrentModificationException
                        synchronized (localApps) {
                            return localApps.values().stream().map(AppStub::getAppMeta).collect(Collectors.toList());
                        }
                    }
                };
                localInstanceInfo.setId(Constants.LOCAL_INSTANCE_ID);
                localInstanceInfo.setPlatformVersion(qzVersion);
                localInstanceInfo.fillSystemInfo();
                localInstanceInfo.setHost("localhost");

                // 实例端口
                try {
                    Dictionary<String, Object> httpServerConfig = configAdmin.getConfiguration("qingzhou-http-server", null).getProperties();
                    if (httpServerConfig == null) { // 配置缺失不阻断实例列表：端口留空由调用方按未就绪处理
                        logger.warn("missing configuration: qingzhou-http-server");
                    } else {
                        Object port = httpServerConfig.get("port");
                        if (port != null) {
                            try {
                                localInstanceInfo.setPort(Integer.parseInt(String.valueOf(port)));
                            } catch (NumberFormatException e) {
                                // 端口缺失/非法不阻断实例列表：端口留默认值由调用方按未就绪处理
                                logger.warn("illegal qingzhou-http-server port: " + port);
                            }
                        }
                    }
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
            return localInstanceInfo;
        }
    }

    @Override
    public List<String> getAllLocalApps() {
        return new ArrayList<>(localApps.keySet());
    }

    @Override
    public AppStubLocal getLocalApp(String appCode) {
        return localApps.get(appCode);
    }

    @Override
    public List<String> getAllRemoteInstances() {
        return new ArrayList<>(remoteInstances.keySet());
    }

    @Override
    public InstanceInfo getRemoteInstance(String instanceId) {
        return remoteInstances.get(instanceId);
    }

    @Override
    public List<String> getAllRemoteApps(String instanceId) {
        InstanceInfo instanceInfo = remoteInstances.get(instanceId);
        if (instanceInfo == null) return null;
        return instanceInfo.getAppMetas().stream().map(appMeta -> appMeta.getApp().code).collect(Collectors.toList());
    }

    @Override
    public AppStubRemote getRemoteApp(String instanceId, String appCode) {
        InstanceInfo instanceInfo = remoteInstances.get(instanceId);
        // 心跳中断的实例可能仍然存活：离线记录只读复用，调用失败由调用方容错
        boolean offline = instanceInfo == null;
        if (offline) instanceInfo = findOfflineInstance(instanceId);
        if (instanceInfo == null) return null;
        for (AppMeta appMeta : instanceInfo.getAppMetas()) {
            if (appMeta.getApp().code.equals(appCode)) {
                return new AppStubRemoteImpl(this, instanceInfo, appMeta, offline);
            }
        }
        return null;
    }

    private InstanceInfo findOfflineInstance(String instanceId) {
        synchronized (offlineInstances) {
            for (InstanceInfo instanceInfo : offlineInstances.values()) {
                if (instanceId.equals(instanceInfo.getId())) return instanceInfo;
            }
        }
        return null;
    }

    @Override
    public void addRemoteInstance(InstanceInfo instanceInfo) {
        // 先填充存活时间再发布：健康检查线程可能在此期间遍历表，
        // 若先 put 后填，新对象会短暂带着 lastRefreshTime=0 出现，被立即剔除（实例周期性抖动的根因之一）。
        // 重复注册同样要填：新对象的 lastRefreshTime 为 0，不填则重注册恢复路径必然被健康检查删除。
        instanceInfo.refreshTime();
        InstanceInfo previous = remoteInstances.put(instanceInfo.getId(), instanceInfo);
        registryDataVersion.incrementAndGet();
        logInstanceChange(previous == null ? "bind" : "update", instanceInfo);

        // 同一主机和端口的实例重新上线，之前留下的离线记录作废
        synchronized (offlineInstances) {
            offlineInstances.remove(instanceInfo.getHost() + ":" + instanceInfo.getPort());
        }
    }

    @Override
    public void removeRemoteInstance(String instanceId) {
        InstanceInfo removed = remoteInstances.remove(instanceId);
        registryDataVersion.incrementAndGet();
        if (removed == null) return;
        logInstanceChange("unbind", removed);

        // 被移除的实例留一条离线记录供实例中心展示；下线时间取移除的时刻
        synchronized (offlineInstances) {
            offlineInstances.put(removed.getHost() + ":" + removed.getPort(), removed);
            while (offlineInstances.size() > 100) { // 只保留最近 100 个
                offlineInstances.remove(offlineInstances.keySet().iterator().next());
            }
        }
    }

    private void logInstanceChange(String action, InstanceInfo instanceInfo) {
        String appCodes = instanceInfo.getAppMetas().stream()
                .map(appMeta -> appMeta.getApp().code).collect(Collectors.joining(","));
        logger.info(String.format("%s instance: %s:%s, apps: %s", action,
                Logs.sanitize(instanceInfo.getHost()), instanceInfo.getPort(),
                appCodes.isEmpty() ? "-" : Logs.sanitize(appCodes)));
    }

    @Override
    public List<InstanceInfo> getOfflineInstances() {
        synchronized (offlineInstances) {
            return new ArrayList<>(offlineInstances.values());
        }
    }

    @Override
    public int clearOfflineInstances() {
        synchronized (offlineInstances) {
            int removed = offlineInstances.size();
            offlineInstances.clear();
            // 离线记录是应用列表与离线操作的数据来源：内容变了必须递增版本，否则各端缓存不失效
            if (removed > 0) registryDataVersion.incrementAndGet();
            return removed;
        }
    }

    @Override
    public Set<Metric> collectMetrics() {
        Set<Metric> metrics = new HashSet<>();
        metrics.add(Metric.of("remote_instances", getAllRemoteInstances().size(), Metric.Type.GAUGE));
        metrics.add(Metric.of("local_apps", getAllLocalApps().size(), Metric.Type.GAUGE));
        return metrics;
    }
}
