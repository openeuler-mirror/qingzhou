package qingzhou.registry.web;

import java.util.*;
import java.util.function.Function;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.dto.meta.*;
import qingzhou.http.server.*;
import qingzhou.json.Json;
import qingzhou.registry.*;
import qingzhou.registry.impl.AppStates;

/**
 * 资产台账：把实例和应用整理成一份台账，供控制台「资产台账」页展示。
 * 数据全部来自注册中心内存，不对实例发起调用，所以离线实例也能列出；离线记录只存基本字段，其上的应用不再列出。
 * 在线状态和心跳时间实时变化，所以不走 cache_key 缓存，每次都返回完整数据。
 */
@Component(property = HttpHandler.HANDLE_PATH + "=/ledger",
        service = {AssetLedgerHandler.class, HttpHandler.class})
public class AssetLedgerHandler implements HttpHandler {
    @Reference
    private Registry registry;
    @Reference
    private Json json;
    @Reference
    private I18nService i18nService;

    @Override
    public void handle(HttpRequest httpRequest, HttpResponse httpResponse) throws Exception {
        Map<String, Object> responseBody = new HashMap<>();
        responseBody.put("data", getFunction().apply(httpRequest::getParameter));
        httpResponse.contentTypeJsonUtf8().send(json.toJson(responseBody));
    }

    /**
     * 台账数据：页面接口与「资产台账」技能的工具共用同一份，保证 AI 看到的和页面一致。
     * 不继承 AbstractMetaHandler：在线状态和心跳时间每次都在变，调用方不要传 cache_key
     */
    public Function<WebParameters, Object> getFunction() {
        return context -> build(context.getParameter("lang"));
    }

    private Map<String, Object> build(String lang) {
        List<Map<String, Object>> instances = new ArrayList<>();
        List<Map<String, Object>> apps = new ArrayList<>();

        InstanceInfo local = registry.getLocalInstance();
        Map<String, Object> localItem = instance(local, true);
        instances.add(localItem);
        for (String appCode : registry.getAllLocalApps()) {
            AppStubLocal stub = registry.getLocalApp(appCode);
            if (stub == null || stub.getAppMeta() == null) continue;
            App app = stub.getAppMeta().getApp();
            if (app != null) {
                apps.add(app(local, app, stub, true, lang));
            }
        }
        localItem.put("appCount", apps.size());

        List<InstanceInfo> remotes = new ArrayList<>();
        for (String id : registry.getAllRemoteInstances()) {
            InstanceInfo remote = registry.getRemoteInstance(id);
            if (remote != null) remotes.add(remote); // 实例可能被健康检查并发移除
        }
        remotes.sort(Comparator.comparing(InstanceInfo::getHost));
        for (InstanceInfo remote : remotes) addInstance(instances, apps, remote, true, lang);
        for (InstanceInfo offline : registry.getOfflineInstances()) addInstance(instances, apps, offline, false, lang);

        Map<String, Object> data = new HashMap<>();
        data.put("instances", instances);
        data.put("apps", apps);
        return data;
    }

    // 写入一个远端实例（在线或离线）及其应用；应用数按实际列出的应用统计，离线实例没有应用记录，应用数为 0
    // 远程实例的应用元数据随注册报文上报，直接从实例信息里取，不发起远程调用。
    // 探测型应用的进程号由实例随注册报文更新（状态变化会触发重新注册），与应用列表接口的判定依据相同
    private void addInstance(List<Map<String, Object>> instances, List<Map<String, Object>> apps,
                             InstanceInfo info, boolean online, String lang) {
        Map<String, Object> item = instance(info, online);
        instances.add(item);
        int before = apps.size();
        for (AppMeta appMeta : info.getAppMetas()) {
            if (appMeta != null && appMeta.getApp() != null) {
                apps.add(app(info, appMeta.getApp(), null, online, lang));
            }
        }
        item.put("appCount", apps.size() - before);
    }

    private Map<String, Object> instance(InstanceInfo info, boolean online) {
        Map<String, Object> item = new HashMap<>();
        item.put("instanceId", info.getId());
        item.put("host", info.getHost());
        item.put("port", info.getPort());
        item.put("version", info.getPlatformVersion());
        item.put("online", online);
        // 本实例不上报心跳，视为刚刚刷新过
        item.put("lastHeartbeatAt", Constants.LOCAL_INSTANCE_ID.equals(info.getId()) ? System.currentTimeMillis() : info.getRefreshTime());
        item.put("os", info.getOs());
        item.put("cpuCores", info.getCpuCores());
        item.put("totalMemoryBytes", info.getTotalMemoryBytes());
        return item;
    }

    // 本地应用传 stub 以便读取运行时进程号；远端应用没有本地 stub，进程号由实例随注册报文上报
    private Map<String, Object> app(InstanceInfo instance, App app, AppStubLocal appStubLocal, boolean online, String lang) {
        Map<String, Object> item = new HashMap<>();
        item.put("instanceId", instance.getId());
        item.put("appCode", app.code);
        item.put("name", AppInfo.appName(app, lang, i18nService));
        item.put("labels", AppInfo.splitLabels(app.labels));
        item.put("type", app.detectionEnabled ? "detected" : "builtin");
        // 实例离线时应用一定没有在运行，不再按进程号判定
        item.put("state", online ? AppStates.getState(app, appStubLocal) : "notRunning");
        item.put("detectedPath", app.detectedPath == null ? "" : app.detectedPath);
        return item;
    }
}
