package qingzhou.app.nacos;

import java.util.*;

import qingzhou.api.*;
import qingzhou.api.action.*;
import qingzhou.api.annotations.*;
import qingzhou.json.Json;

@Model(code = "nacos-service", order = 2, icon = "Cpu",
        name = {"服务管理", "en:Service Management"}, info = {"Nacos服务注册与发现管理", "en:Nacos Service Discovery Management"})
public class NacosService extends NacosModelBase implements Page, Show, Add, Delete {

    @ModelField(id = true, name = {"记录标识", "en:Record Id"}, info = {"由命名空间、分组与服务名编码而成，供详情与写操作定位", "en:Encoded locator of namespace/group/service"})
    public String id;
    @ModelField(name = {"服务名称", "en:Service Name"}, info = {"Nacos 服务名", "en:Service name"}, list = true, show = true, add = true, required = true, search = true)
    public String serviceName;
    @ModelField(name = {"分组", "en:Group"}, info = {"服务分组，默认 DEFAULT_GROUP", "en:Service group"}, list = true, show = true, add = true)
    public String groupName = NacosConstants.DEFAULT_GROUP;
    @ModelField(name = {"命名空间", "en:Namespace"}, info = {"列表显示命名空间名称；新增时可填命名空间 ID 或名称，留空为 public", "en:Namespace id or name"}, list = true, show = true, add = true, search = true)
    public String namespace;
    @ModelField(name = {"实例数", "en:Instance Count"}, info = {"该服务注册的实例总数", "en:Registered instance count"}, list = true, show = true)
    public String instanceCount;
    @ModelField(name = {"健康实例数", "en:Healthy Count"}, info = {"心跳正常的实例数", "en:Healthy instance count"}, list = true, show = true)
    public String healthyCount;
    @ModelField(name = {"集群数", "en:Cluster Count"}, info = {"服务下的集群数量", "en:Cluster count"}, list = true, show = true)
    public String clusterCount;
    @ModelField(name = {"IP", "en:IP"}, info = {"首个实例的 IP，注册实例时填写", "en:IP of the first instance"}, show = true, add = true)
    public String ip;
    @ModelField(name = {"端口", "en:Port"}, info = {"实例端口", "en:Instance port"}, show = true, add = true, input_type = InputType.number, min_value = 1, max_value = 65535)
    public Integer port;
    @ModelField(name = {"权重", "en:Weight"}, info = {"负载均衡权重，0~1", "en:Load balance weight"}, show = true, add = true, input_type = InputType.decimal, min_value = 0, max_value = 1)
    public Double weight = NacosConstants.DEFAULT_WEIGHT;
    @ModelField(name = {"是否健康", "en:Healthy"}, info = {"实例心跳状态", "en:Instance health"}, show = true, input_type = InputType.bool)
    public Boolean healthy;
    @ModelField(name = {"临时实例", "en:Ephemeral"}, info = {"默认注册持久实例：控制台注册没有客户端心跳，临时实例会在约 15 秒后被 Nacos 自动剔除", "en:Persistent by default; ephemeral instances expire without client heartbeats"}, show = true, add = true, input_type = InputType.bool)
    public Boolean ephemeral = Boolean.FALSE;
    @ModelField(name = {"集群", "en:Cluster"}, info = {"实例所属集群", "en:Instance cluster"}, show = true, add = true)
    public String clusterName = NacosConstants.DEFAULT_CLUSTER;
    @ModelField(name = {"保护阈值", "en:Protect Threshold"}, info = {"健康实例比例低于该值时不再剔除实例", "en:Protect threshold"}, show = true)
    public String protectThreshold;
    @ModelField(name = {"元数据", "en:Metadata"}, info = {"实例/服务元数据（JSON）", "en:Metadata in JSON"}, show = true, add = true, input_type = InputType.textarea)
    public String metadata;

    @Override
    public List<String[]> page(int pageNum, int pageSize, Map<String, String> query, String[] listFields) {
        try {
            NacosApi nacosApi = getNacosApi();
            Map<String, String> names = namespaceNames(nacosApi);
            String tenant = resolveNamespace(query.get("namespace"), names);
            Map<String, Object> data = nacosApi.getCatalogServices(pageNum, pageSize, tenant,
                    query.get("serviceName"), query.get("groupName"));
            List<Object> services = asList(data == null ? null : data.get("serviceList"));

            List<Map<String, String>> items = new ArrayList<>();
            if (services != null) {
                for (Object serviceObj : services) {
                    Map<String, Object> service = asMap(serviceObj);
                    if (service == null) continue;
                    String name = stringOf(service, "name");
                    String group = getOrDefault(stringOf(service, "groupName"), NacosConstants.DEFAULT_GROUP);

                    Map<String, String> info = new LinkedHashMap<>();
                    info.put("id", NacosLocator.encode(tenant, group, name));
                    info.put("serviceName", name);
                    info.put("groupName", group);
                    info.put("namespace", namespaceLabel(tenant, names));
                    info.put("instanceCount", stringOf(service, "ipCount"));
                    info.put("healthyCount", stringOf(service, "healthyInstanceCount"));
                    info.put("clusterCount", stringOf(service, "clusterCount"));
                    items.add(info);
                }
            }
            return toRows(items, listFields);
        } catch (Exception e) {
            logError("Nacos service query failed", e);
            return Collections.emptyList();
        }
    }

    @Override
    public int total(Map<String, String> query) {
        try {
            NacosApi nacosApi = getNacosApi();
            String tenant = resolveNamespace(query == null ? null : query.get("namespace"), namespaceNames(nacosApi));
            Map<String, Object> data = nacosApi.getCatalogServices(1, 1, tenant,
                    query == null ? null : query.get("serviceName"), query == null ? null : query.get("groupName"));
            Object count = data == null ? null : data.get("count");
            return count instanceof Number ? ((Number) count).intValue() : 0;
        } catch (Exception e) {
            logError("Nacos service count failed", e);
            return 0;
        }
    }

    @Override
    public boolean contains(String id) {
        try {
            String[] locator = NacosLocator.decode(id, 3);
            Map<String, Object> detail = getNacosApi().getServiceDetail(fullName(locator[1], locator[2]), locator[0]);
            return detail != null && locator[2].equals(stringOf(detail, "name"));
        } catch (Exception e) {
            logError("Nacos service query failed", e);
            return false;
        }
    }

    @Override
    public Map<String, String> show(String id) {
        String[] locator = NacosLocator.decode(id, 3);
        String tenant = locator[0];
        String group = locator[1];
        String name = locator[2];

        Map<String, String> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("serviceName", name);
        result.put("groupName", group);
        try {
            NacosApi nacosApi = getNacosApi();
            result.put("namespace", namespaceLabel(tenant, namespaceNames(nacosApi)));

            Map<String, Object> detail = nacosApi.getServiceDetail(fullName(group, name), tenant);
            if (detail != null) {
                result.put("protectThreshold", stringOf(detail, "protectThreshold"));
                Map<String, Object> meta = asMap(detail.get("metadata"));
                if (meta != null && !meta.isEmpty()) {
                    result.put("metadata", getAppContext().getService(Json.class).toJson(meta));
                }
                List<Object> clusters = asList(detail.get("clusters"));
                if (clusters != null && !clusters.isEmpty()) {
                    List<String> clusterNames = new ArrayList<>();
                    result.put("clusterCount", String.valueOf(clusters.size()));
                    for (Object clusterObj : clusters) {
                        Map<String, Object> cluster = asMap(clusterObj);
                        if (cluster != null) clusterNames.add(stringOf(cluster, "name"));
                    }
                    result.put("clusterName", String.join(", ", clusterNames));
                }
            }

            Map<String, Object> instances = nacosApi.getServiceInstances(fullName(group, name), tenant);
            List<Object> hosts = asList(instances == null ? null : instances.get("hosts"));
            int total = hosts == null ? 0 : hosts.size();
            int healthy = 0;
            if (hosts != null) {
                for (Object hostObj : hosts) {
                    Map<String, Object> host = asMap(hostObj);
                    if (host != null && Boolean.TRUE.equals(host.get("healthy"))) healthy++;
                }
                if (!hosts.isEmpty()) {
                    Map<String, Object> first = asMap(hosts.get(0));
                    if (first != null) {
                        result.put("ip", stringOf(first, "ip"));
                        result.put("port", stringOf(first, "port"));
                        result.put("weight", stringOf(first, "weight"));
                        result.put("healthy", stringOf(first, "healthy"));
                        result.put("ephemeral", stringOf(first, "ephemeral"));
                        if (!result.containsKey("clusterName")) result.put("clusterName", stringOf(first, "clusterName"));
                        Map<String, Object> meta = asMap(first.get("metadata"));
                        if (meta != null && !meta.isEmpty() && !result.containsKey("metadata")) {
                            result.put("metadata", getAppContext().getService(Json.class).toJson(meta));
                        }
                    }
                }
            }
            result.put("instanceCount", String.valueOf(total));
            result.put("healthyCount", String.valueOf(healthy));
        } catch (Exception e) {
            logError("Nacos service query failed", e);
        }
        return result;
    }

    @Override
    public void add(Map<String, String> data) throws Exception {
        String serviceName = getOrDefault(data.get("serviceName"), getOrDefault(data.get("id"), null));
        if (serviceName == null) throw new Exception("服务名称不能为空");
        String ip = getOrDefault(data.get("ip"), null);
        if (ip == null) throw new Exception("实例 IP 不能为空");
        int port;
        try {
            port = Integer.parseInt(getOrDefault(data.get("port"), null));
        } catch (Exception e) {
            throw new Exception("实例端口必须为 1~65535 的整数");
        }
        if (port < 1 || port > 65535) throw new Exception("实例端口必须为 1~65535 的整数");

        double weight = NacosConstants.DEFAULT_WEIGHT;
        String weightStr = data.get("weight");
        if (weightStr != null && !weightStr.trim().isEmpty()) {
            try {
                weight = Double.parseDouble(weightStr.trim());
            } catch (NumberFormatException e) {
                throw new Exception("权重必须为 0~1 的数字");
            }
        }
        String group = getOrDefault(data.get("groupName"), NacosConstants.DEFAULT_GROUP);
        String clusterName = getOrDefault(data.get("clusterName"), NacosConstants.DEFAULT_CLUSTER);
        boolean ephemeral = !"false".equalsIgnoreCase(String.valueOf(data.get("ephemeral")));
        String metadata = normalizeMetadata(data.get("metadata"));

        NacosApi nacosApi = getNacosApi();
        String tenant = resolveNamespace(data.get("namespace"), namespaceNames(nacosApi));
        double finalWeight = weight;
        try {
            writeOrFail(NacosConstants.ERROR_SERVICE_REGISTER_FAILED, "Nacos 未确认实例注册结果",
                    () -> nacosApi.registerInstance(serviceName, group, ip, port, finalWeight, tenant, clusterName, metadata, ephemeral));
        } catch (Exception e) {
            String message = e.getMessage() == null ? "" : e.getMessage();
            // 持久实例写 Raft 组，组内无主时 Nacos 直接 500：给出可执行的处置建议，而不是抛出裸堆栈
            if (message.contains("did not find the Leader") || message.contains("ConsistencyException")) {
                throw new Exception("注册持久实例失败：该 Nacos 的 Raft 组当前无主（持久化实例依赖 Raft 复制）。"
                        + "可改为勾选“临时实例”(ephemeral=true) 注册，或先修复集群 Raft 后再试。原始错误: " + message, e);
            }
            throw e;
        }
    }

    @Override
    public void delete(String id) throws Exception {
        String[] locator = NacosLocator.decode(id, 3);
        NacosApi nacosApi = getNacosApi();
        String serviceName = fullName(locator[1], locator[2]);
        try {
            nacosApi.deleteService(serviceName, locator[0]);
        } catch (IllegalStateException e) {
            String message = e.getMessage() == null ? "" : e.getMessage();
            // Nacos 不允许删除仍有实例的服务，这里按运维习惯先注销实例再重试，避免用户来回操作
            if (message.contains("not empty")) {
                unregisterAll(nacosApi, serviceName, locator[0]);
                nacosApi.deleteService(serviceName, locator[0]);
                return;
            }
            throw new Exception(raftAdvice("删除服务", message), e);
        }
    }

    /**
     * 服务元数据落在 Raft 组里，组内无主时 Nacos 只回 500，这里补充可执行的处置建议。
     */
    private String raftAdvice(String action, String message) {
        if (message.contains("did not find the Leader") || message.contains("ConsistencyException")) {
            return action + "失败：该 Nacos 的 Raft 组当前无主（服务/配置元数据依赖 Raft 复制），需先修复集群 Raft。原始错误: " + message;
        }
        return action + "失败: " + message;
    }

    /**
     * 注销服务下全部实例：持久化实例必须显式带 ephemeral=false，否则 Nacos 不会真正删除。
     */
    private void unregisterAll(NacosApi nacosApi, String serviceName, String namespaceId) throws Exception {
        Map<String, Object> instances = nacosApi.getServiceInstances(serviceName, namespaceId);
        List<Object> hosts = asList(instances == null ? null : instances.get("hosts"));
        if (hosts == null) return;
        for (Object hostObj : hosts) {
            Map<String, Object> host = asMap(hostObj);
            if (host == null) continue;
            Object port = host.get("port");
            if (!(port instanceof Number)) continue;
            String clusterName = getOrDefault(stringOf(host, "clusterName"), NacosConstants.DEFAULT_CLUSTER);
            boolean ephemeral = !Boolean.FALSE.equals(host.get("ephemeral"));
            nacosApi.deleteInstance(serviceName, stringOf(host, "ip"), ((Number) port).intValue(),
                    clusterName, namespaceId, ephemeral);
        }
    }

    @ModelAction(name = {"查询实例", "en:Query Instances"}, info = {"查询服务的所有实例", "en:Query all instances of the service"})
    public void queryInstances(Request request) {
        String id = request.getId();
        if (id == null || id.trim().isEmpty()) {
            request.getResponse().message("服务标识不能为空").messageLevel(Response.MessageLevel.error);
            return;
        }
        try {
            String[] locator = NacosLocator.decode(id, 3);
            request.getResponse().data(getNacosApi().getServiceInstances(fullName(locator[1], locator[2]), locator[0]));
        } catch (Exception e) {
            request.getResponse().message("查询失败: " + e.getMessage()).messageLevel(Response.MessageLevel.error);
        }
    }

    /**
     * Nacos 的实例级接口用 group@@service 定位服务，服务目录接口则把两者分开返回。
     */
    private String fullName(String group, String serviceName) {
        String effectiveGroup = getOrDefault(group, NacosConstants.DEFAULT_GROUP);
        return serviceName.startsWith(effectiveGroup + "@@") ? serviceName : effectiveGroup + "@@" + serviceName;
    }

    /**
     * 元数据须为 JSON 对象，空值不传，避免把空串塞给 Nacos 解析失败。
     */
    @SuppressWarnings("unchecked")
    private String normalizeMetadata(String metadata) throws Exception {
        if (metadata == null || metadata.trim().isEmpty()) return null;
        Object parsed = getAppContext().getService(Json.class).fromJson(metadata, Object.class);
        if (!(parsed instanceof Map)) throw new Exception("元数据必须是 JSON 对象，例如 {\"version\":\"1.0\"}");
        return getAppContext().getService(Json.class).toJson((Map<String, Object>) parsed);
    }

    private String resolveNamespace(String input, Map<String, String> names) {
        String value = input == null ? "" : input.trim();
        if (value.isEmpty() || NacosConstants.PUBLIC_NAMESPACE.equals(value)) return NacosConstants.EMPTY_NAMESPACE;
        if (names.containsKey(value)) return value;
        for (Map.Entry<String, String> entry : names.entrySet()) {
            if (value.equals(entry.getValue())) return entry.getKey();
        }
        return value;
    }
}
