package qingzhou.registry.ai;

import java.util.*;

import qingzhou.dto.meta.AppMeta;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.registry.I18nService;
import qingzhou.registry.Registry;
import qingzhou.registry.web.*;

/**
 * 资产台账的产生方：实例清单取自 {@link Instance}、应用清单取自 {@link AppList}，
 * 与页面接口共用同一份数据函数，保证 AI 看到的和页面一致。
 * 「资产台账」工具原样返回它，部署分布与实例应用两个统计工具以它为查询底料，三者口径一致。
 * <p>
 * AppList 只含本地与在线远端实例的应用；台账口径要求离线实例的应用也列出（一律 notRunning），
 * 故对离线实例按上报留存的元数据补齐一段，不发起远程调用。
 */
final class AssetLedger {
    static final String INSTANCES = "instances";
    static final String APPS = "apps";

    private AssetLedger() {
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> build(Instance instance, AppList appList, Registry registry,
                                     I18nService i18nService, WebParameters params) {
        List<Map<String, Object>> apps = new ArrayList<>(
                (List<Map<String, Object>>) appList.getFunction().apply(params));
        String lang = params.getParameter("lang");
        for (InstanceInfo offline : registry.getOfflineInstances()) {
            for (AppMeta appMeta : offline.getAppMetas()) {
                if (appMeta != null && appMeta.getApp() != null) {
                    apps.add(AppInfo.appInfo(offline.getId(), appMeta.getApp(), i18nService, lang, null, false));
                }
            }
        }
        Map<String, Object> data = new HashMap<>();
        data.put(INSTANCES, instance.getFunction().apply(params));
        data.put(APPS, apps);
        return data;
    }
}