package qingzhou.registry.web;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.dto.meta.App;
import qingzhou.dto.meta.ModelAction;
import qingzhou.http.server.HttpHandler;
import qingzhou.json.Json;
import qingzhou.registry.AppStub;
import qingzhou.registry.AppStubLocal;
import qingzhou.registry.Constants;
import qingzhou.registry.I18nService;
import qingzhou.registry.Registry;
import qingzhou.registry.impl.AppStates;

@Component(property = HttpHandler.HANDLE_PATH + "=/app/info",
        service = {AppInfo.class, HttpHandler.class})
public class AppInfo extends AbstractMetaHandler {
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

    private final Function<WebParameters, Object> function = (context) -> {
        String instanceId = context.getParameter(WebParameters.INSTANCE_ID);
        String appCode = context.getParameter(WebParameters.APP_CODE);
        if (instanceId == null || appCode == null) return null;

        AppStub appStub = registry.getAppStub(instanceId, appCode);
        if (appStub == null) return null;

        App app = appStub.getAppMeta().getApp();
        String lang = context.getParameter("lang");

        // 本机应用传本地 stub 以读取运行时进程号；远端实例的进程号随注册报文上报，传 null 走元数据
        AppStubLocal localStub = Constants.LOCAL_INSTANCE_ID.equals(instanceId) ? registry.getLocalApp(appCode) : null;
        // 与 /app/list 共用同一份基础字段，口径一致（含标签、探测路径与运行状态）
        Map<String, Object> appMetaInfo = basicInfo(instanceId, app, lang,
                AppStates.getState(app, localStub), i18nService);

        List<Map<String, Object>> models = new ArrayList<>();
        app.models.forEach(model -> {
            Map<String, Object> modelBasicInfo = new HashMap<>();
            modelBasicInfo.put(WebParameters.MODEL_CODE, model.code);
            modelBasicInfo.put("icon", model.icon);
            modelBasicInfo.put("menu", model.menu);
            modelBasicInfo.put("order", model.order + "");
            modelBasicInfo.put("name", i18nService.getI18n(model.name, lang));

            List<String> actionCodes = new ArrayList<>();
            for (ModelAction action : model.actions) {
                actionCodes.add(action.code);
            }
            modelBasicInfo.put("actions", actionCodes);

            models.add(modelBasicInfo);
        });
        appMetaInfo.put("models", models);

        List<Map<String, String>> menus = new ArrayList<>();
        app.menus.forEach(menu -> {
            Map<String, String> menuMetaInfo = new HashMap<>();
            menuMetaInfo.put("code", menu.code);
            menuMetaInfo.put("icon", menu.icon);
            menuMetaInfo.put("parent", menu.parent);
            menuMetaInfo.put("order", menu.order + "");
            menuMetaInfo.put("name", i18nService.getI18n(menu.name, lang));
            menus.add(menuMetaInfo);
        });
        appMetaInfo.put("menus", menus);

        List<Map<String, String>> i18ns = new ArrayList<>();
        app.i18ns.forEach(i18n -> {
            Map<String, String> map = new HashMap<>();
            map.put("code", i18n.code);
            map.put("name", i18nService.getI18n(i18n.name, lang));
            i18ns.add(map);
        });
        appMetaInfo.put("i18ns", i18ns);

        return appMetaInfo;
    };

    public Function<WebParameters, Object> getFunction() {
        return function;
    }

    /**
     * 应用基础字段的唯一拼装处：应用列表、应用详情与资产台账共用，
     * 避免各自翻译、各自拆标签导致字段口径漂移（如详情缺少标签与运行状态）。
     * 输出：实例编号、应用编码、图标名或路径、名称、描述、标签（逗号分隔）、探测路径、运行状态；
     * 图标内容不在这里，客户端另行请求 /-/icon。
     */
    static Map<String, Object> basicInfo(String instanceId, App app, String lang, String state, I18nService i18nService) {
        Map<String, Object> info = new HashMap<>();
        info.put(WebParameters.INSTANCE_ID, instanceId);
        info.put(WebParameters.APP_CODE, app.code);
        info.put("icon", app.icon); // 只给图标名或路径，图片内容由客户端另行请求 /-/icon
        info.put("name", appName(app, lang, i18nService));
        info.put("info", i18nService.getI18n(app.info, lang));
        // 应用标签，逗号分隔的字符串；没有设置标签时为空字符串
        info.put("labels", String.join(",", splitLabels(app.labels)));
        // 探测型应用才有值，用于前端区分同名的多实例；没有时为空字符串
        info.put("detectedPath", app.detectedPath == null ? "" : app.detectedPath);
        info.put("state", state);
        return info;
    }

    static String appName(App app, String lang, I18nService i18nService) {
        return i18nService.getI18n(app.name, lang);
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