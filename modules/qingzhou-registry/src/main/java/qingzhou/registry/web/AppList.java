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
        List<Map<String, Object>> appBasicInfoList = new ArrayList<>();
        for (String localApp : registry.getAllLocalApps()) {
            AppStubLocal stub = registry.getLocalApp(localApp);
            if (stub == null || stub.getAppMeta() == null) continue;
            App app = stub.getAppMeta().getApp();
            if (app != null) {
                appBasicInfoList.add(appInfo(registry.getLocalInstance(), app, lang, stub));
            }
        }
        registry.getAllRemoteInstances().forEach(instance -> {
            InstanceInfo remoteInstance = registry.getRemoteInstance(instance);
            // 实例可能被健康检查并发移除，实例信息可能为 null
            if (remoteInstance == null) return;
            // 直接从 InstanceInfo 取 meta，避免为读元数据组装重量级远程调用桩
            for (qingzhou.dto.meta.AppMeta appMeta : remoteInstance.getAppMetas()) {
                if (appMeta == null || appMeta.getApp() == null) continue;
                appBasicInfoList.add(appInfo(remoteInstance, appMeta.getApp(), lang, null));
            }
        });
        return appBasicInfoList;
    };

    public Function<WebParameters, Object> getFunction() {
        return function;
    }

    private Map<String, Object> appInfo(InstanceInfo instanceInfo, App app, String lang, AppStubLocal appStubLocal) {
        return AppInfo.basicInfo(instanceInfo.getId(), app, lang, AppStates.getState(app, appStubLocal), i18nService);
    }
}