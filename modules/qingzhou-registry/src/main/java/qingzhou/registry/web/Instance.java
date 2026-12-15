package qingzhou.registry.web;

import java.util.*;
import java.util.function.Function;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.http.server.HttpHandler;
import qingzhou.json.Json;
import qingzhou.registry.Constants;
import qingzhou.registry.Registry;

@Component(property = HttpHandler.HANDLE_PATH + "=/instance",
        service = {Instance.class, HttpHandler.class})
public class Instance extends AbstractMetaHandler {

    @Reference
    protected void setRegistry(Registry registry) {
        this.registry = registry;
    }

    @Reference
    protected void setJson(Json json) {
        this.json = json;
    }

    private final Function<WebParameters, Object> function = context -> {
        List<InstanceInfo> instanceList = new ArrayList<>();
        for (String id : registry.getAllRemoteInstances()) {
            InstanceInfo remote = registry.getRemoteInstance(id);
            if (remote == null) continue; // 实例可能被健康检查并发移除
            instanceList.add(remote);
        }
        instanceList.sort(Comparator.comparing(InstanceInfo::getHost));
        instanceList.add(0, registry.getLocalInstance());

        // 实例中心：带 detail 参数时返回实时状态（在线情况、上次心跳时间、系统信息）和离线实例。
        // 心跳时间每次都在变，所以调用方不要传 cache_key，不走缓存
        if (context.getParameter("detail") != null) {
            List<Map<String, String>> details = new ArrayList<>();
            for (InstanceInfo info : instanceList) details.add(instanceDetail(info, true));
            for (InstanceInfo info : registry.getOfflineInstances()) details.add(instanceDetail(info, false));
            return details;
        }

        List<Map<String, String>> result = new ArrayList<>();
        for (InstanceInfo info : instanceList) {
            Map<String, String> item = new HashMap<>();
            item.put(WebParameters.INSTANCE_ID, info.getId());
            item.put("host", info.getHost());
            item.put("port", String.valueOf(info.getPort()));
            result.add(item);
        }
        return result;
    };

    // 本实例的编号固定为 "-"（见 Constants.LOCAL_INSTANCE_ID），它不上报心跳，视为始终在线
    private Map<String, String> instanceDetail(InstanceInfo info, boolean online) {
        boolean local = Constants.LOCAL_INSTANCE_ID.equals(info.getId());
        Map<String, String> item = new HashMap<>();
        item.put(WebParameters.INSTANCE_ID, info.getId());
        item.put("host", info.getHost());
        item.put("port", String.valueOf(info.getPort()));
        item.put("version", info.getPlatformVersion());
        item.put("domain", info.getDomain() == null ? "" : info.getDomain());
        item.put("local", String.valueOf(local));
        item.put("online", String.valueOf(online));
        item.put("lastHeartbeatAt", String.valueOf(local ? System.currentTimeMillis() : info.getRefreshTime()));
        item.put("appCount", String.valueOf(info.getAppMetas().size()));
        // 旧版本的实例没有上报系统信息，这些字段为空
        item.put("os", info.getOs());
        item.put("cpuCores", String.valueOf(info.getCpuCores()));
        item.put("totalMemoryBytes", String.valueOf(info.getTotalMemoryBytes()));
        item.put("pid", String.valueOf(info.getPid()));
        item.put("jvmVendor", info.getJvmVendor());
        item.put("jvmVersion", info.getJvmVersion());
        item.put("javaHome", info.getJavaHome());
        item.put("home", info.getHome());
        return item;
    }

    public Function<WebParameters, Object> getFunction() {
        return function;
    }
}