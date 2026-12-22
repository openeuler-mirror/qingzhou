package qingzhou.registry.web;

import java.util.*;
import java.util.function.Function;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.dto.meta.App;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.http.server.HttpHandler;
import qingzhou.json.Json;
import qingzhou.registry.*;
import qingzhou.registry.impl.AppStates;

@Component(property = HttpHandler.HANDLE_PATH + "=/app/list",
        service = {AppList.class, HttpHandler.class})
public class AppList extends AbstractMetaHandler {
    @Reference
    private I18nService i18nService;

    @Reference
    protected void setRegistry(Registry registry) {
        this.registry = registry;
    }

    @Reference
    protected void setJson(Json json) {
        this.json = json;
    }

    private final Function<WebParameters, Object> function = context -> {
        String lang = context.getParameter("lang");
        List<Map<String, String>> appBasicInfoList = new ArrayList<>();
        for (String localApp : registry.getAllLocalApps()) {
            AppStubLocal stub = registry.getLocalApp(localApp);
            if (stub == null || stub.getAppMeta() == null) continue;
            App app = stub.getAppMeta().getApp();
            if (app != null) {
                appBasicInfoList.add(appInfo(registry.getLocalInstance(), app, lang, stub, false));
            }
        }
        registry.getAllRemoteInstances().forEach(instance -> {
            InstanceInfo remoteInstance = registry.getRemoteInstance(instance);
            // 实例可能被健康检查并发移除，实例信息可能为 null
            if (remoteInstance == null) return;
            addRemoteApps(appBasicInfoList, remoteInstance, lang, false);
        });
        // 心跳中断的实例可能仍然存活：离线记录里的应用同样列出，仍可打开与操作
        for (InstanceInfo offlineInstance : registry.getOfflineInstances()) {
            addRemoteApps(appBasicInfoList, offlineInstance, lang, true);
        }
        return appBasicInfoList;
    };

    public Function<WebParameters, Object> getFunction() {
        return function;
    }

    // 直接从 InstanceInfo 取 meta，避免为读元数据组装重量级远程调用桩
    private void addRemoteApps(List<Map<String, String>> appBasicInfoList, InstanceInfo instanceInfo, String lang, boolean offline) {
        for (qingzhou.dto.meta.AppMeta appMeta : instanceInfo.getAppMetas()) {
            if (appMeta == null || appMeta.getApp() == null) continue;
            appBasicInfoList.add(appInfo(instanceInfo, appMeta.getApp(), lang, null, offline));
        }
    }

    private Map<String, String> appInfo(InstanceInfo instanceInfo, App app, String lang, AppStubLocal appStubLocal, boolean offline) {
        Map<String, String> appInfo = new HashMap<>();
        appInfo.put(WebParameters.INSTANCE_ID, instanceInfo.getId());
        appInfo.put(WebParameters.APP_CODE, app.code);
        appInfo.put("icon", app.icon); // 只给图标名或路径，图片内容由客户端另行请求 /-/icon
        appInfo.put("name", i18nService.getI18n(app.name, lang));
        appInfo.put("info", i18nService.getI18n(app.info, lang));
        // 应用标签，逗号分隔的字符串；没有设置标签时为空字符串
        appInfo.put("labels", String.join(",", splitLabels(app.labels)));
        // 探测型应用才有值，用于前端区分同名的多实例
        appInfo.put("detectedPath", app.detectedPath);
        // 离线实例的应用统一记为未运行（与台账口径一致），不再按进程号判定
        appInfo.put("state", offline ? AppStates.NOT_RUNNING : AppStates.getState(app, appStubLocal));
        if (offline) {
            // 前端的实例地址表只含在线实例：离线应用自带地址
            appInfo.put("host", instanceInfo.getHost());
            appInfo.put("port", String.valueOf(instanceInfo.getPort()));
        }

        return appInfo;
    }

    static List<String> splitLabels(String labels) {
        List<String> result = new ArrayList<>();
        if (labels == null) return result;
        for (String label : labels.split(",")) {
            String trimmed = label.trim();
            if (!trimmed.isEmpty() && !result.contains(trimmed)) result.add(trimmed);
        }
        return result;
    }
}