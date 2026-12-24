package qingzhou.registry.ai;

import java.util.*;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.ai.ToolService;
import qingzhou.dto.meta.*;
import qingzhou.json.Json;
import qingzhou.registry.*;
import qingzhou.registry.web.AppInfo;
import qingzhou.registry.web.Instance;

/**
 * 资产台账：把实例和应用整理成一份台账，供「资产台账」技能使用。
 * 控制台「资产台账」页不再请求后台，直接用应用列表和实例列表整理，所以这里不再提供页面接口。
 * 数据全部来自注册中心内存，不对实例发起调用，所以离线实例也能列出；离线记录只存基本字段，其上的应用不再列出。
 * <p>
 * 字段与 /instance、/app/info 共用同一 builder：实例字段为字符串（online/port/appCount 等），
 * 应用 labels 为逗号分隔字符串。
 */
@Component(property = {
        ToolService.TOOL_LABEL + "=" + AssetLedgerSkill.TOOL_LABEL,

        ToolService.TOOL_NAME + "=" + AssetLedgerTool.NAME,
        ToolService.TOOL_DESCRIPTION + "=该接口返回轻舟平台的资产台账。instances 是全部实例（含离线实例），" +
                "每项包含 instanceId（实例 ID，本实例固定为 -）、host、port、online（是否在线）、lastHeartbeatAt（上次心跳时间）、" +
                "version、os、cpuCores、totalMemoryBytes、appCount。apps 是这些实例上登记的全部应用，每项包含 instanceId（所在实例）、" +
                "appCode（应用编码）、name（应用名称）、labels（应用标签）、type（builtin 内置型 / detected 探测型）、" +
                "state（running 运行中 / notRunning 已探测到程序但没有运行 / notFound 已登记但没有探测到程序）、detectedPath（安装路径）。" +
                "实例离线时其上的应用一律为 notRunning。"})
public class AssetLedgerTool implements ToolService {
    static final String NAME = "AssetLedgerTool";

    @Reference
    private Json json;
    @Reference
    private Registry registry;
    @Reference
    private I18nService i18nService;

    @Override
    public String invoke(Map<String, Object> toolArgs) throws Exception {
        Object lang = toolArgs.get("lang");
        return json.toJson(build(lang == null ? null : lang.toString()));
    }

    private Map<String, Object> build(String lang) {
        List<Map<String, Object>> instances = new ArrayList<>();
        List<Map<String, Object>> apps = new ArrayList<>();

        InstanceInfo local = registry.getLocalInstance();
        instances.add(Instance.instanceInfo(local, true));
        for (String appCode : registry.getAllLocalApps()) {
            AppStubLocal stub = registry.getLocalApp(appCode);
            if (stub == null || stub.getAppMeta() == null) continue;
            App app = stub.getAppMeta().getApp();
            if (app != null) {
                apps.add(app(local, app, stub, true, lang));
            }
        }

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

    // 写入一个远端实例（在线或离线）及其应用。实例与应用分别与 /instance、/app/info 共用同一 builder，口径一致：
    // 实例字段为字符串（online/port/appCount 等），应用 labels 为逗号分隔字符串。
    // appCount 取自实例上报的应用元数据条数（离线实例为留存的上报值）。
    // 远程实例的应用元数据随注册报文上报，直接从实例信息里取，不发起远程调用。
    // 探测型应用的进程号由实例随注册报文更新（状态变化会触发重新注册），与应用列表接口的判定依据相同
    private void addInstance(List<Map<String, Object>> instances, List<Map<String, Object>> apps,
                             InstanceInfo info, boolean online, String lang) {
        instances.add(Instance.instanceInfo(info, online));
        for (AppMeta appMeta : info.getAppMetas()) {
            if (appMeta != null && appMeta.getApp() != null) {
                apps.add(app(info, appMeta.getApp(), null, online, lang));
            }
        }
    }

    // 本地应用传 stub 以便读取运行时进程号；远端应用没有本地 stub，进程号由实例随注册报文上报。
    // 实例离线时应用一定没有在运行，由 AppStates 按 online 统一判定
    private Map<String, Object> app(InstanceInfo instance, App app, AppStubLocal appStubLocal, boolean online, String lang) {
        return AppInfo.appInfo(instance.getId(), app, i18nService, lang, appStubLocal, online);
    }
}
