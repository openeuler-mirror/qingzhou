package qingzhou.registry.web;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.dto.meta.App;
import qingzhou.dto.meta.AppMeta;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.json.Json;
import qingzhou.registry.AppStubLocal;
import qingzhou.registry.Constants;
import qingzhou.registry.I18nService;
import qingzhou.registry.Registry;

/**
 * AI台账：把实例和应用整理成一份台账，供 AI 工作台「AI台账」页展示。
 * 数据全部来自注册中心内存，不对实例发起调用，所以离线实例及其上的应用也能列出。
 * 在线状态和心跳时间实时变化，所以不走 cache_key 缓存，每次都返回完整数据。
 */
@Component(property = HttpHandler.HANDLE_PATH + "=/ledger",
        service = {LedgerHandler.class, HttpHandler.class})
public class LedgerHandler implements HttpHandler {
    @Reference
    private Registry registry;
    @Reference
    private Json json;
    @Reference
    private I18nService i18nService;

    @Override
    public void handle(HttpRequest httpRequest, HttpResponse httpResponse) throws Exception {
        Map<String, Object> responseBody = new HashMap<>();
        responseBody.put("data", build(httpRequest.getParameter("lang")));
        httpResponse.contentTypeJsonUtf8().send(json.toJson(responseBody));
    }

    Map<String, Object> build(String lang) {
        List<Map<String, Object>> instances = new ArrayList<>();
        List<Map<String, Object>> apps = new ArrayList<>();

        InstanceInfo local = registry.getLocalInstance();
        instances.add(instance(local, true));
        for (String appCode : registry.getAllLocalApps()) {
            AppStubLocal stub = registry.getLocalApp(appCode);
            if (stub == null || stub.getAppMeta() == null) continue;
            App app = stub.getAppMeta().getApp();
            if (app != null) apps.add(app(local, app, detectedPid(stub), true, lang));
        }

        List<InstanceInfo> remotes = new ArrayList<>();
        for (String id : registry.getAllRemoteInstances()) {
            InstanceInfo remote = registry.getRemoteInstance(id);
            if (remote != null) remotes.add(remote); // 实例可能被健康检查并发移除
        }
        remotes.sort(Comparator.comparing(InstanceInfo::getHost));
        for (InstanceInfo remote : remotes) {
            instances.add(instance(remote, true));
            for (AppMeta appMeta : remote.getAppMetas()) addRemoteApp(apps, remote, appMeta, true, lang);
        }
        for (InstanceInfo offline : registry.getOfflineInstances()) {
            instances.add(instance(offline, false));
            for (AppMeta appMeta : offline.getAppMetas()) addRemoteApp(apps, offline, appMeta, false, lang);
        }

        // 应用数按台账中实际列出的应用统计，与下方应用列表保持一致
        Map<String, Integer> appCounts = new HashMap<>();
        for (Map<String, Object> item : apps) {
            String instanceId = (String) item.get("instanceId");
            appCounts.put(instanceId, appCounts.getOrDefault(instanceId, 0) + 1);
        }
        for (Map<String, Object> item : instances) {
            item.put("appCount", appCounts.getOrDefault((String) item.get("instanceId"), 0));
        }

        Map<String, Object> data = new HashMap<>();
        data.put("instances", instances);
        data.put("apps", apps);
        return data;
    }

    private Long detectedPid(AppStubLocal stub) {
        return stub.getAppContext() == null ? null : stub.getAppContext().getDetectedPid();
    }

    // 远程实例的应用元数据随注册报文上报，直接从实例信息里取，不发起远程调用。
    // 探测型应用的进程号由实例随注册报文更新（状态变化会触发重新注册），与应用列表接口的判定依据相同
    private void addRemoteApp(List<Map<String, Object>> apps, InstanceInfo instance, AppMeta appMeta, boolean online, String lang) {
        if (appMeta == null || appMeta.getApp() == null) return;
        App app = appMeta.getApp();
        apps.add(app(instance, app, app.detectedPid, online, lang));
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

    private Map<String, Object> app(InstanceInfo instance, App app, Long detectedPid, boolean online, String lang) {
        Map<String, Object> item = new HashMap<>();
        item.put("instanceId", instance.getId());
        item.put("appCode", app.code);
        item.put("name", i18nService.getI18n(app.name, lang));
        item.put("labels", AppList.splitLabels(app.labels));
        item.put("type", app.detectionEnabled ? "detected" : "builtin");
        // 实例离线时应用一定没有在运行，不再按进程号判定
        item.put("state", online ? AppList.getState(app, detectedPid) : "notRunning");
        item.put("detectedPath", app.detectedPath == null ? "" : app.detectedPath);
        return item;
    }
}
