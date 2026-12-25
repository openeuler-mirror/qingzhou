package qingzhou.registry.web;

import java.util.*;
import java.util.function.Function;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.http.server.*;
import qingzhou.json.Json;
import qingzhou.logger.audit.AuditEvent;
import qingzhou.logger.audit.AuditLogger;
import qingzhou.registry.Constants;
import qingzhou.registry.Registry;

/**
 * 实例元数据（在线 + 离线）。
 * <p>
 * GET：统一返回实例信息（在线情况、上次心跳时间、系统信息，含离线实例）。
 * 心跳时间随心跳变化，但只有注册、应用变更才改变数据版本，所以仍支持 cache_key：
 * 版本未变时只下发实时字段（实例编号、在线情况、上次心跳时间），系统信息等由调用方沿用上次收到的。
 * DELETE：清空离线实例记录。
 */
@Component(property = {HttpHandler.HANDLE_PATH + "=/instance", HttpHandler.HANDLE_METHODS + "=GET,DELETE"},
        service = {Instance.class, HttpHandler.class})
public class Instance extends AbstractMetaHandler {
    // 实例信息字段名：AI 查询工具（LedgerQueries）跨包消费，由产生方定义
    public static final String HOST = "host";
    public static final String PORT = "port";
    public static final String ONLINE = "online";
    // 查询参数：true 时省略系统信息字段（AI 统计实例数/查 IP 用不到），页面不传、行为不变
    public static final String BRIEF = "brief";
    // 本类拼装用字段名
    private static final String LOCAL = "local";
    // 应用数量字段：AI 概览快照（InvokeActionSkill）跨包消费，由产生方定义
    public static final String APP_COUNT = "appCount";

    @Reference
    private AuditLogger auditLogger;

    @Reference
    protected void setRegistry(Registry registry) {
        this.registry = registry;
    }

    @Reference
    protected void setJson(Json json) {
        this.json = json;
    }

    /**
     * DELETE /instance：清空离线实例记录，只删离线表，在线实例不受影响；所有登录用户可调用，操作记审计。
     * 其余请求按参数查询实例元数据。
     */
    @Override
    protected Object handleRequest(HttpRequest httpRequest, HttpResponse httpResponse) throws Exception {
        if (!"DELETE".equals(httpRequest.getMethod())) return super.handleRequest(httpRequest, httpResponse);

        int removed = registry.clearOfflineInstances();
        auditLogger.record(AuditEvent.of(httpRequest.getPrincipal(), "clear_offline", "instance", "offline",
                true, httpRequest.getRemoteHost(), httpRequest.getTraceId(), "removed=" + removed,
                httpRequest.getHeader("User-Agent")));
        return Collections.singletonMap("removed", removed);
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

        // 统一返回实例信息（在线 + 离线），不再按 detail 参数分两档：
        // 只取 instanceId/host/port 的调用方拿到的是超集，多余字段与离线条目不影响其用途。
        List<Map<String, Object>> result = new ArrayList<>();
        for (InstanceInfo info : instanceList) result.add(instanceInfo(info, true));
        for (InstanceInfo info : registry.getOfflineInstances()) result.add(instanceInfo(info, false));
        // brief：AI 统计实例数/查 IP 用不到系统信息，省略以缩减回传；页面不传、行为不变。台账走静态 instanceInfo，不受影响
        if (context != null && "true".equals(context.getParameter(BRIEF))) {
            List<String> coreKeys = Arrays.asList(WebParameters.INSTANCE_ID, HOST, PORT, ONLINE, LOCAL, APP_COUNT);
            for (Map<String, Object> item : result) item.keySet().retainAll(coreKeys);
        }
        return result;
    };

    /**
     * cache_key 与数据版本一致：系统信息、地址、应用数都没有变化，只下发随心跳变化的实时字段；
     * 调用方把它并入上次收到的实例信息。响应结构与未命中时一致，另带 unchanged 标记。
     */
    @Override
    protected boolean onCacheHit(HttpRequest httpRequest, HttpResponse httpResponse) throws Exception {
        List<Map<String, Object>> states = new ArrayList<>();
        for (String id : registry.getAllRemoteInstances()) {
            InstanceInfo remote = registry.getRemoteInstance(id);
            if (remote != null) states.add(instanceState(id, true, remote.getRefreshTime()));
        }
        states.add(instanceState(Constants.LOCAL_INSTANCE_ID, true, System.currentTimeMillis()));
        for (InstanceInfo info : registry.getOfflineInstances()) {
            states.add(instanceState(info.getId(), false, info.getRefreshTime()));
        }
        Map<String, Object> responseBody = new HashMap<>();
        responseBody.put("data", states);
        responseBody.put("unchanged", true);
        responseBody.put(CACHE_KEY, registry.getRegistryDataVersion());
        httpResponse.contentTypeJsonUtf8().send(json.toJson(responseBody));
        return true;
    }

    /** 随心跳变化的实时字段：在线情况与上次心跳时间 */
    private static Map<String, Object> instanceState(String id, boolean online, long lastHeartbeatAt) {
        Map<String, Object> item = new HashMap<>();
        item.put(WebParameters.INSTANCE_ID, id);
        item.put("online", String.valueOf(online));
        item.put("lastHeartbeatAt", String.valueOf(lastHeartbeatAt));
        return item;
    }

    // 本实例的编号固定为 "-"（见 Constants.LOCAL_INSTANCE_ID），它不上报心跳，视为始终在线。
    // AI「资产台账」工具复用同一 builder：实例字段统一为字符串（含 online/port 等），类型归一由前端在数据边界完成
    public static Map<String, Object> instanceInfo(InstanceInfo info, boolean online) {
        boolean local = Constants.LOCAL_INSTANCE_ID.equals(info.getId());
        Map<String, Object> item = instanceState(info.getId(), online,
                local ? System.currentTimeMillis() : info.getRefreshTime());
        item.put("host", info.getHost());
        item.put("port", String.valueOf(info.getPort()));
        item.put("version", info.getPlatformVersion());
        item.put("domain", info.getDomain() == null ? "" : info.getDomain());
        item.put("local", String.valueOf(local));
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