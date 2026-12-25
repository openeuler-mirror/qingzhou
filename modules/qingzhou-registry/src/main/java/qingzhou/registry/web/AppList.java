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
    // 查询参数：true 时只留 instanceId/appCode/name/state（AI 名称→appCode 解析与计数用不到其余字段），页面不传、行为不变
    public static final String BRIEF = "brief";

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
                appBasicInfoList.add(buildAppInfo(registry.getLocalInstance(), app, lang, stub));
            }
        }

        registry.getAllRemoteInstances().forEach(instance -> {
            InstanceInfo remoteInstance = registry.getRemoteInstance(instance);
            // 实例可能被健康检查并发移除，实例信息可能为 null
            if (remoteInstance == null) return;
            // 直接从 InstanceInfo 取 meta，避免为读元数据组装重量级远程调用桩
            for (qingzhou.dto.meta.AppMeta appMeta : remoteInstance.getAppMetas()) {
                if (appMeta == null || appMeta.getApp() == null) continue;
                appBasicInfoList.add(buildAppInfo(remoteInstance, appMeta.getApp(), lang, null));
            }
        });

        // brief：AI 名称→appCode 解析与计数用不到 icon/描述/标签等，省略以缩减回传；页面不传、行为不变。台账/详情走静态 AppInfo.appInfo，不受影响
        if ("true".equals(context.getParameter(BRIEF))) {
            List<String> coreKeys = Arrays.asList(WebParameters.INSTANCE_ID, WebParameters.APP_CODE, AppInfo.NAME, AppInfo.STATE);
            for (Map<String, Object> item : appBasicInfoList) item.keySet().retainAll(coreKeys);
        }
        return appBasicInfoList;
    };

    public Function<WebParameters, Object> getFunction() {
        return function;
    }

    private Map<String, Object> buildAppInfo(InstanceInfo instanceInfo, App app, String lang, AppStubLocal appStubLocal) {
        return AppInfo.appInfo(instanceInfo.getId(), app,
                i18nService, lang,
                appStubLocal, true);
    }
}