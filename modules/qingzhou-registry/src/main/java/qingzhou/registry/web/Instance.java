package qingzhou.registry.web;

import java.util.*;
import java.util.function.Function;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.json.Json;
import qingzhou.logger.audit.AuditEvent;
import qingzhou.logger.audit.AuditLogger;
import qingzhou.registry.Constants;
import qingzhou.registry.Registry;

/**
 * 实例元数据（在线 + 离线）。
 * <p>
 * GET：带 detail 参数时返回实例详情（含离线实例），不带时只返回实例编号与地址；
 * DELETE：清空离线实例记录。
 */
@Component(property = {HttpHandler.HANDLE_PATH + "=/instance", HttpHandler.HANDLE_METHODS + "=GET,DELETE"},
        service = {Instance.class, HttpHandler.class})
public class Instance extends AbstractMetaHandler {
    private AuditLogger auditLogger;

    @Reference
    protected void setRegistry(Registry registry) {
        this.registry = registry;
    }

    @Reference
    protected void setJson(Json json) {
        this.json = json;
    }

    @Reference
    protected void setAuditLogger(AuditLogger auditLogger) {
        this.auditLogger = auditLogger;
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