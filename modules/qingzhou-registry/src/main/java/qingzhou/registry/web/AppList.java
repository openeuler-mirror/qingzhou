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

    private Map<String, String> appInfo(InstanceInfo instanceInfo, App app, String lang, AppStubLocal appStubLocal) {
        Map<String, String> appInfo = new HashMap<>();
        appInfo.put(WebParameters.INSTANCE_ID, instanceInfo.getId());
        appInfo.put(WebParameters.APP_CODE, app.code);
        appInfo.put("icon", app.icon); // 只给图标名或路径，图片内容由客户端另行请求 /-/icon
        appInfo.put("name", i18nService.getI18n(app.name, lang));
        appInfo.put("info", i18nService.getI18n(app.info, lang));
        // 应用标签，逗号分隔的字符串；没有设置标签时为空字符串
        appInfo.put("labels", normalizeLabels(app.labels));
        // 探测型应用才有值，用于前端区分同名的多实例
        appInfo.put("detectedPath", app.detectedPath);
        // 设置应用状态
        appInfo.put("state", getState(app, appStubLocal));

        return appInfo;
    }

    /**
     * 整理逗号分隔的标签原文：去掉首尾空格和空项，重复的只保留第一个，保持书写顺序，再用逗号拼回。
     * 标签本身不能包含逗号。
     */
    static String normalizeLabels(String labels) {
        return String.join(",", splitLabels(labels));
    }

    private static List<String> splitLabels(String labels) {
        List<String> result = new ArrayList<>();
        if (labels == null) return result;
        for (String label : labels.split(",")) {
            String trimmed = label.trim();
            if (!trimmed.isEmpty() && !result.contains(trimmed)) result.add(trimmed);
        }
        return result;
    }

    private String getState(App app, AppStubLocal appStubLocal) {
        String STATE_RUNNING = "running";
        if (!app.detectionEnabled) return STATE_RUNNING;

        if (app.detectedPath == null || app.detectedPath.isEmpty()) return "notFound";

        if (appStubLocal != null) {
            app.detectedPid = appStubLocal.getAppContext().getDetectedPid();
        }
        return app.detectedPid == null ? "notRunning" : STATE_RUNNING;
    }
}