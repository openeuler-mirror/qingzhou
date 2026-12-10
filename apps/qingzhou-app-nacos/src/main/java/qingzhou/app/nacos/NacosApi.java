package qingzhou.app.nacos;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import qingzhou.http.client.*;
import qingzhou.json.Json;

/**
 * Nacos Open API 封装：统一拼装凭据、构造请求与解析响应。
 *
 * <p>同一套模型同时适配 2.x 与 3.x：首次访问时探测服务端版本，2.x 走 /nacos/v1/*，
 * 3.x 走 /nacos/v3/admin/*（3.2.0 起 v1/v2 接口已从主发行包移除），
 * 模型层拿到的仍是同一份数据结构，不需要感知版本差异。
 *
 * <p>凭据来源：2.x 用配置里的密钥本地签发 accessToken；3.x 管理接口按用户身份做权限校验，
 * 自签 token 会被拒，改用配置里的 nacos.core.auth.server.identity.key/value 作为请求头。
 * 两者都取自被管实例自身的配置，因此仍然无需人工录入账号密码。
 */
public class NacosApi {
    // 版本探测结果按服务地址缓存，避免每次请求都多打一次探测
    private static final long DIALECT_TTL_MS = 60 * 1000L;
    private static final Map<String, Object[]> DIALECT_CACHE = new ConcurrentHashMap<>();

    private final HttpClient httpClient;
    private final Json json;
    private final String serverAddr;
    private final String accessToken;
    private final String identityKey;
    private final String identityValue;

    public NacosApi(HttpClient httpClient, Json json, String serverAddr, String accessToken) {
        this(httpClient, json, serverAddr, accessToken, null, null);
    }

    public NacosApi(HttpClient httpClient, Json json, String serverAddr, String accessToken,
                    String identityKey, String identityValue) {
        this.httpClient = httpClient;
        this.json = json;
        this.serverAddr = serverAddr;
        this.accessToken = accessToken;
        this.identityKey = identityKey;
        this.identityValue = identityValue;
    }

    /**
     * 本实例连接的服务地址，供仪表盘展示与排障。
     */
    public String serverAddr() {
        return serverAddr;
    }

    // ==================== 服务端状态 ====================

    /**
     * 未鉴权的服务端自述：版本、单机/集群、是否开启鉴权。
     */
    public Map<String, Object> getServerState() throws Exception {
        if (!isV3()) return parseMap(httpGet(NacosConstants.SERVER_STATE_PATH, null));
        Map<String, Object> data = v3DataMap(NacosConstants.V3_STATE_PATH, null, "查询服务端状态");
        if (data == null) return null;
        Map<String, Object> normalized = new LinkedHashMap<>(data);
        // 3.x 叫 startup_mode，统一成仪表盘使用的 standalone_mode
        if (!normalized.containsKey("standalone_mode") && normalized.get("startup_mode") != null) {
            normalized.put("standalone_mode", normalized.get("startup_mode"));
        }
        return normalized;
    }

    /**
     * 运行期指标：服务数、实例数、客户端数、CPU、负载。
     *
     * <p>3.2.0 起运维 API 不再提供进程级指标接口，这里先兼容仍保留 v1 接口的 3.0/3.1；
     * 取不到时按服务目录汇总服务数与实例数，其余指标由仪表盘显示为 "-"，不编造数据。
     */
    public Map<String, Object> getOperatorMetrics() throws Exception {
        if (!isV3()) return parseMap(httpGet(NacosConstants.OPERATOR_METRICS_PATH, params("onlyStatus", "false")));

        try {
            Map<String, Object> legacy = parseMap(httpGet(NacosConstants.OPERATOR_METRICS_PATH, params("onlyStatus", "false")));
            if (legacy != null && legacy.get("serviceCount") != null) return legacy;
        } catch (Exception ignored) {
            // 3.2+ 该接口已移除，按下面的汇总方式兜底
        }

        int serviceCount = 0;
        int instanceCount = 0;
        List<Object> namespaces = getNamespaces();
        if (namespaces != null) {
            for (Object namespaceObj : namespaces) {
                Map<String, Object> namespace = asMap(namespaceObj);
                if (namespace == null) continue;
                String namespaceId = stringOf(namespace, "namespace");
                Map<String, Object> page = getCatalogServices(1, 1000, v3Namespace(namespaceId), null, null);
                if (page == null) continue;
                serviceCount += intOf(page.get("count"));
                List<Object> services = asList(page.get("serviceList"));
                if (services == null) continue;
                for (Object serviceObj : services) {
                    Map<String, Object> service = asMap(serviceObj);
                    if (service != null) instanceCount += intOf(service.get("ipCount"));
                }
            }
        }
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("serviceCount", serviceCount);
        metrics.put("instanceCount", instanceCount);
        return metrics;
    }

    /**
     * 集群节点列表：单机模式下只有自身一个节点，集群模式下返回全部成员。
     */
    public List<Object> getClusterNodes() throws Exception {
        if (isV3()) {
            List<Object> nodes = v3DataList(NacosConstants.V3_CLUSTER_NODES_PATH, null, "查询集群节点");
            return nodes == null ? Collections.emptyList() : nodes;
        }
        Map<String, Object> body = parseMap(httpGet(NacosConstants.CLUSTER_NODES_PATH, null));
        Object data = body == null ? null : body.get("data");
        if (!(data instanceof List)) {
            throw new IllegalStateException("集群节点接口返回异常: " + (body == null ? "空响应" : body));
        }
        return asList(data);
    }

    /**
     * 存活/就绪探针。2.x 返回纯文本 OK，3.x 返回 {"code":0,"data":"ok"}。
     */
    public boolean isHealthy(String path) throws Exception {
        boolean v3 = isV3();
        String requestPath = path;
        if (v3) {
            if (path.endsWith("readiness")) requestPath = NacosConstants.V3_READINESS_PATH;
            else if (path.endsWith("liveness")) requestPath = NacosConstants.V3_LIVENESS_PATH;
        }
        Response response = httpGet(requestPath, null);
        if (response == null || response.getStatus() != 200) return false;
        String body = bodyOf(response);
        if (body == null) return false;
        if ("OK".equalsIgnoreCase(body.trim())) return true;
        try {
            Map<String, Object> envelope = asMap(json.fromJson(body, Object.class));
            if (envelope == null) return false;
            Object code = envelope.get("code");
            Object data = envelope.get("data");
            return code instanceof Number && ((Number) code).intValue() == 0
                    && data != null && "ok".equalsIgnoreCase(String.valueOf(data).trim());
        } catch (Exception e) {
            return false;
        }
    }

    // ==================== 配置管理 ====================

    /**
     * 配置分页：dataId 非空时按模糊匹配过滤，否则返回全量。
     */
    public Map<String, Object> getConfigs(int pageNo, int pageSize, String tenant, String dataId, String group) throws Exception {
        if (isV3()) {
            Map<String, String> query = params("pageNo", pageNo, "pageSize", pageSize,
                    "namespaceId", v3Namespace(tenant));
            String keyword = emptyIfNull(dataId).trim();
            if (!keyword.isEmpty()) {
                // 3.x 的模糊查询要求通配符，裸关键字匹配不到任何配置
                query.put("dataId", keyword.startsWith("*") ? keyword : "*" + keyword + "*");
                query.put("search", "blur");
            }
            if (notEmpty(group)) query.put("groupName", group);

            Map<String, Object> data = v3DataMap(NacosConstants.V3_CONFIG_LIST_PATH, query, "查询配置");
            List<Object> items = data == null ? null : asList(data.get("pageItems"));
            if (items != null) {
                for (Object itemObj : items) {
                    Map<String, Object> item = asMap(itemObj);
                    if (item == null) continue;
                    // 列表与详情统一按 2.x 的字段名（tenant/group）交给模型层
                    item.put("tenant", stringOf(item, "namespaceId"));
                    item.put("group", stringOf(item, "groupName"));
                }
            }
            return data;
        }

        String keyword = emptyIfNull(dataId);
        Map<String, String> query = params("search", keyword.isEmpty() ? "accurate" : "blur",
                "dataId", keyword, "group", emptyIfNull(group),
                "tenant", emptyIfNull(tenant), "pageNo", pageNo, "pageSize", pageSize);
        return parseMap(httpGet(NacosConstants.CONFIGS_PATH, query));
    }

    /**
     * 配置正文。刚发布的配置在 Nacos 本地缓存尚未刷新时会短暂 404，这里按"暂无内容"返回，
     * 由调用方回退到 show=all 的库内查询，避免把 404 文案当成配置内容展示。
     */
    public String getConfigContent(String dataId, String group, String tenant) throws Exception {
        if (isV3()) {
            Map<String, Object> info = getConfigInfo(dataId, group, tenant);
            Object content = info == null ? null : info.get("content");
            return content == null ? null : String.valueOf(content);
        }
        Response response = httpGet(NacosConstants.CONFIGS_PATH, configQuery(dataId, group, tenant));
        if (response == null || response.getStatus() != 200) return null;
        return bodyOf(response);
    }

    public Map<String, Object> getConfigInfo(String dataId, String group, String tenant) throws Exception {
        if (isV3()) {
            Map<String, String> query = params("dataId", dataId, "groupName", group,
                    "namespaceId", v3Namespace(tenant));
            try {
                Map<String, Object> data = v3DataMap(NacosConstants.V3_CONFIG_PATH, query, "查询配置详情");
                if (data != null) {
                    data.put("tenant", stringOf(data, "namespaceId"));
                    data.put("group", stringOf(data, "groupName"));
                }
                return data;
            } catch (IllegalStateException e) {
                if (isNotFound(e)) return null;
                throw e;
            }
        }

        Map<String, String> query = configQuery(dataId, group, tenant);
        query.put("show", "all");
        return parseMap(httpGet(NacosConstants.CONFIGS_PATH, query));
    }

    public boolean publishConfig(String dataId, String group, String content, String type, String tenant) throws Exception {
        if (isV3()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("dataId", dataId);
            body.put("groupName", group);
            body.put("namespaceId", v3Namespace(tenant));
            body.put("content", content);
            if (notEmpty(type)) body.put("type", type);
            return ok(httpWrite(NacosConstants.V3_CONFIG_PATH, body, HttpMethod.POST), "发布配置");
        }

        Map<String, Object> body = new HashMap<>();
        body.put("dataId", dataId);
        body.put("group", group);
        body.put("content", content);
        body.put("type", type);
        // public 命名空间不传 tenant，Nacos 才按默认空间处理
        if (tenant != null && !tenant.isEmpty()) body.put("tenant", tenant);
        return ok(httpWrite(NacosConstants.CONFIGS_PATH, body, HttpMethod.POST), "发布配置");
    }

    public boolean deleteConfig(String dataId, String group, String tenant) throws Exception {
        if (isV3()) {
            Map<String, String> query = params("dataId", dataId, "groupName", group,
                    "namespaceId", v3Namespace(tenant));
            return ok(httpDelete(NacosConstants.V3_CONFIG_PATH, query), "删除配置");
        }
        return ok(httpDelete(NacosConstants.CONFIGS_PATH, configQuery(dataId, group, tenant)), "删除配置");
    }

    // ==================== 服务管理 ====================

    /**
     * 服务目录分页：一次请求带回实例数、健康实例数与集群数，
     * 比先查服务列表再逐个查实例少 N 次调用。
     */
    public Map<String, Object> getCatalogServices(int pageNo, int pageSize, String namespaceId,
                                                  String serviceName, String groupName) throws Exception {
        if (isV3()) {
            Map<String, String> query = params("pageNo", pageNo, "pageSize", pageSize,
                    "namespaceId", v3Namespace(namespaceId));
            if (notEmpty(serviceName)) query.put("serviceNameParam", serviceName);
            if (notEmpty(groupName)) query.put("groupNameParam", groupName);

            Map<String, Object> data = v3DataMap(NacosConstants.V3_SERVICE_LIST_PATH, query, "查询服务");
            if (data == null) return null;
            Map<String, Object> normalized = new LinkedHashMap<>();
            List<Object> pageItems = asList(data.get("pageItems"));
            normalized.put("serviceList", pageItems == null ? new ArrayList<>() : pageItems);
            // 2.x 用 count，3.x 叫 totalCount
            normalized.put("count", data.get("totalCount"));
            return normalized;
        }

        Map<String, String> query = params("pageNo", pageNo, "pageSize", pageSize,
                "namespaceId", emptyIfNull(namespaceId), "hasIpCount", "true");
        if (notEmpty(serviceName)) query.put("serviceNameParam", serviceName);
        if (notEmpty(groupName)) query.put("groupNameParam", groupName);
        return parseMap(httpGet(NacosConstants.CATALOG_SERVICES_PATH, query));
    }

    /**
     * 服务详情；服务不存在时返回 null，由模型层表达"不存在"。
     */
    public Map<String, Object> getServiceDetail(String serviceName, String namespaceId) throws Exception {
        if (isV3()) {
            String[] groupAndName = splitService(serviceName);
            Map<String, String> query = params("serviceName", groupAndName[1], "groupName", groupAndName[0],
                    "namespaceId", v3Namespace(namespaceId));
            Map<String, Object> data;
            try {
                data = v3DataMap(NacosConstants.V3_SERVICE_PATH, query, "查询服务详情");
            } catch (IllegalStateException e) {
                if (isNotFound(e)) return null;
                throw e;
            }
            if (data == null) return null;
            data.put("name", stringOf(data, "serviceName"));
            // 3.x 用 clusterMap，转成 2.x 的 clusters 列表，模型层无需分支
            Map<String, Object> clusterMap = asMap(data.get("clusterMap"));
            List<Object> clusters = new ArrayList<>();
            if (clusterMap != null) {
                for (Map.Entry<String, Object> entry : clusterMap.entrySet()) {
                    Map<String, Object> cluster = asMap(entry.getValue());
                    if (cluster == null) cluster = new LinkedHashMap<>();
                    cluster.put("name", entry.getKey());
                    clusters.add(cluster);
                }
            }
            data.put("clusters", clusters);
            return data;
        }

        Map<String, String> query = params("serviceName", serviceName);
        if (notEmpty(namespaceId)) query.put("namespaceId", namespaceId);
        Response response = httpGet(NacosConstants.SERVICE_DETAIL_PATH, query);
        if (response == null || response.getStatus() != 200) return null;
        return parseMap(response);
    }

    public Map<String, Object> getServiceInstances(String serviceName, String namespaceId) throws Exception {
        if (isV3()) {
            String[] groupAndName = splitService(serviceName);
            Map<String, String> query = params("serviceName", groupAndName[1], "groupName", groupAndName[0],
                    "namespaceId", v3Namespace(namespaceId));
            List<Object> hosts;
            try {
                hosts = v3DataList(NacosConstants.V3_INSTANCE_LIST_PATH, query, "查询实例");
            } catch (IllegalStateException e) {
                if (isNotFound(e)) hosts = null;
                else throw e;
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("hosts", hosts == null ? new ArrayList<>() : hosts);
            return result;
        }

        Map<String, String> query = params("serviceName", serviceName);
        if (notEmpty(namespaceId)) query.put("namespaceId", namespaceId);
        return parseMap(httpGet(NacosConstants.INSTANCE_LIST_PATH, query));
    }

    public boolean registerInstance(String serviceName, String groupName, String ip, int port, double weight,
                                    String namespaceId, String clusterName, String metadata, boolean ephemeral) throws Exception {
        if (isV3()) {
            String group = groupName != null ? groupName : NacosConstants.DEFAULT_GROUP;
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("serviceName", stripGroup(serviceName));
            body.put("groupName", group);
            body.put("ip", ip);
            body.put("port", port);
            body.put("weight", weight);
            body.put("namespaceId", v3Namespace(namespaceId));
            body.put("clusterName", clusterName != null ? clusterName : NacosConstants.DEFAULT_CLUSTER);
            body.put("enabled", "true");
            // 控制台注册没有客户端心跳：临时实例会被 Nacos 自动剔除，默认注册持久实例
            body.put("ephemeral", String.valueOf(ephemeral));
            if (notEmpty(metadata)) body.put("metadata", metadata);
            return ok(httpWrite(NacosConstants.V3_INSTANCE_PATH, body, HttpMethod.POST), "注册实例");
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("serviceName", serviceName);
        body.put("groupName", groupName != null ? groupName : NacosConstants.DEFAULT_GROUP);
        body.put("ip", ip);
        body.put("port", port);
        body.put("weight", weight);
        body.put("namespaceId", namespaceId != null ? namespaceId : NacosConstants.PUBLIC_NAMESPACE);
        body.put("clusterName", clusterName != null ? clusterName : NacosConstants.DEFAULT_CLUSTER);
        body.put("healthy", "true");
        body.put("enabled", "true");
        body.put("ephemeral", String.valueOf(ephemeral));
        if (notEmpty(metadata)) body.put("metadata", metadata);
        return ok(httpWrite(NacosConstants.INSTANCE_PATH, body, HttpMethod.POST), "注册实例");
    }

    /**
     * 注销实例：持久化实例必须带 ephemeral=false 才会被真正删除。
     */
    public boolean deleteInstance(String serviceName, String ip, int port, String clusterName,
                                  String namespaceId, boolean ephemeral) throws Exception {
        if (isV3()) {
            String[] groupAndName = splitService(serviceName);
            Map<String, String> query = params("serviceName", groupAndName[1], "groupName", groupAndName[0],
                    "ip", ip, "port", port, "clusterName", clusterName,
                    "ephemeral", ephemeral, "namespaceId", v3Namespace(namespaceId));
            return ok(httpDelete(NacosConstants.V3_INSTANCE_PATH, query), "注销实例");
        }

        Map<String, String> query = params("serviceName", serviceName, "ip", ip, "port", port,
                "clusterName", clusterName, "ephemeral", ephemeral);
        if (notEmpty(namespaceId)) query.put("namespaceId", namespaceId);
        return ok(httpDelete(NacosConstants.INSTANCE_PATH, query), "注销实例");
    }

    /**
     * 删除服务：Nacos 要求先注销全部实例，非空服务会返回 "not empty" 错误，
     * 该错误交由模型层决定是否自动注销后重试。
     */
    public boolean deleteService(String serviceName, String namespaceId) throws Exception {
        if (isV3()) {
            String[] groupAndName = splitService(serviceName);
            Map<String, String> query = params("serviceName", groupAndName[1], "groupName", groupAndName[0],
                    "namespaceId", v3Namespace(namespaceId));
            return ok(httpDelete(NacosConstants.V3_SERVICE_PATH, query), "删除服务");
        }

        Map<String, String> query = params("serviceName", serviceName);
        if (notEmpty(namespaceId)) query.put("namespaceId", namespaceId);
        return ok(httpDelete(NacosConstants.SERVICE_PATH, query), "删除服务");
    }

    // ==================== 命名空间管理 ====================

    @SuppressWarnings("unchecked")
    public List<Object> getNamespaces() throws Exception {
        if (isV3()) {
            List<Object> namespaces = v3DataList(NacosConstants.V3_NAMESPACES_PATH, null, "查询命名空间");
            if (namespaces == null) return null;
            for (Object namespaceObj : namespaces) {
                Map<String, Object> namespace = asMap(namespaceObj);
                if (namespace == null) continue;
                // 3.x 默认空间 id 固定为 public；2.x 为空串，统一归一成空串交给模型层
                if (NacosConstants.PUBLIC_NAMESPACE.equals(stringOf(namespace, "namespace"))) {
                    namespace.put("namespace", NacosConstants.EMPTY_NAMESPACE);
                }
            }
            return namespaces;
        }

        Response result = httpGet(NacosConstants.NAMESPACES_PATH, null);
        String body = bodyOf(result);
        if (body == null || body.isEmpty()) return null;
        Object parsed = json.fromJson(body, Object.class);
        if (parsed instanceof List) return (List<Object>) parsed;
        // 契约适配：部分 Nacos 版本把列表包在 {"data":[...]} 中
        if (parsed instanceof Map) {
            Object data = ((Map<String, Object>) parsed).get("data");
            if (data instanceof List) return (List<Object>) data;
        }
        return null;
    }

    public boolean createNamespace(String namespaceId, String namespaceName, String namespaceDesc) throws Exception {
        if (isV3()) {
            // 3.x 的 namespaceId 为必填，留空时由应用生成，保持"只填名称即可创建"的用法
            String id = notEmpty(namespaceId) ? namespaceId : UUID.randomUUID().toString();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("namespaceId", id);
            body.put("namespaceName", namespaceName);
            body.put("namespaceDesc", namespaceDesc != null ? namespaceDesc : "");
            return ok(httpWrite(NacosConstants.V3_NAMESPACE_PATH, body, HttpMethod.POST), "创建命名空间");
        }

        Map<String, Object> body = new HashMap<>();
        body.put("customNamespaceId", namespaceId != null ? namespaceId : "");
        body.put("namespaceName", namespaceName);
        body.put("namespaceDesc", namespaceDesc != null ? namespaceDesc : "");
        return ok(httpWrite(NacosConstants.NAMESPACES_PATH, body, HttpMethod.POST), "创建命名空间");
    }

    public boolean updateNamespace(String namespaceId, String namespaceName, String namespaceDesc) throws Exception {
        if (isV3()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("namespaceId", v3Namespace(namespaceId));
            body.put("namespaceName", namespaceName);
            body.put("namespaceDesc", namespaceDesc != null ? namespaceDesc : "");
            return ok(httpWrite(NacosConstants.V3_NAMESPACE_PATH, body, HttpMethod.PUT), "更新命名空间");
        }

        Map<String, Object> body = new HashMap<>();
        body.put("namespace", namespaceId);
        body.put("namespaceShowName", namespaceName);
        body.put("namespaceDesc", namespaceDesc != null ? namespaceDesc : "");
        return ok(httpWrite(NacosConstants.NAMESPACES_PATH, body, HttpMethod.PUT), "更新命名空间");
    }

    public boolean deleteNamespace(String namespaceId) throws Exception {
        if (isV3()) {
            return ok(httpDelete(NacosConstants.V3_NAMESPACE_PATH,
                    params("namespaceId", v3Namespace(namespaceId))), "删除命名空间");
        }
        return ok(httpDelete(NacosConstants.NAMESPACES_PATH, params("namespaceId", namespaceId)), "删除命名空间");
    }

    // ==================== 版本探测与请求凭据 ====================

    /**
     * 服务端是否为 3.x：用公开的 /v3/admin/core/state 探测，失败即按 2.x 处理。
     * 结果短时缓存，避免列表翻页时反复探测。
     */
    private boolean isV3() {
        long now = System.currentTimeMillis();
        Object[] cached = DIALECT_CACHE.get(serverAddr);
        if (cached != null && ((Long) cached[0]) > now) return (Boolean) cached[1];

        boolean v3 = false;
        try {
            Response response = httpClient.send(httpClient.buildRequest(serverAddr + NacosConstants.V3_STATE_PATH)
                    .method(HttpMethod.GET));
            String body = bodyOf(response);
            v3 = response != null && response.getStatus() == 200 && body != null && body.contains("\"version\"");
        } catch (Exception ignored) {
            // 探测失败不影响后续请求，真实错误由具体接口给出
        }
        DIALECT_CACHE.put(serverAddr, new Object[]{now + DIALECT_TTL_MS, v3});
        return v3;
    }

    /**
     * 3.x 的默认命名空间是 "public"，2.x 用空串；入参统一归一后再发请求。
     */
    private static String v3Namespace(String namespaceId) {
        return namespaceId == null || namespaceId.trim().isEmpty()
                ? NacosConstants.PUBLIC_NAMESPACE : namespaceId.trim();
    }

    /**
     * 把 2.x 的 "group@@service" 拆成 3.x 需要的 groupName + serviceName。
     */
    private static String[] splitService(String serviceName) {
        String value = serviceName == null ? "" : serviceName.trim();
        int index = value.indexOf("@@");
        if (index > 0) {
            return new String[]{value.substring(0, index), value.substring(index + 2)};
        }
        return new String[]{NacosConstants.DEFAULT_GROUP, value};
    }

    private static String stripGroup(String serviceName) {
        return splitService(serviceName)[1];
    }

    // ==================== HTTP 与解析基础 ====================

    /**
     * 构造查询/表单参数：键为偶数位、值为奇数位，值按 String.valueOf 转换。
     */
    private static Map<String, String> params(Object... kv) {
        Map<String, String> result = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            result.put(String.valueOf(kv[i]), String.valueOf(kv[i + 1]));
        }
        return result;
    }

    /**
     * 配置类接口的三元定位参数 dataId + group + tenant；public 命名空间以空串表示。
     */
    private static Map<String, String> configQuery(String dataId, String group, String tenant) {
        return params("dataId", dataId, "group", group, "tenant", emptyIfNull(tenant));
    }

    private static String emptyIfNull(String value) {
        return value == null ? "" : value;
    }

    private static boolean notEmpty(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private String buildUrl(String path, Map<String, String> queryParams, boolean tokenInQuery) {
        StringBuilder url = new StringBuilder(serverAddr).append(path).append('?');
        if (tokenInQuery && accessToken != null && !accessToken.isEmpty()) {
            url.append("accessToken=").append(urlEncode(accessToken));
        }
        if (queryParams != null) {
            for (Map.Entry<String, String> entry : queryParams.entrySet()) {
                if (url.charAt(url.length() - 1) != '?') url.append('&');
                url.append(urlEncode(entry.getKey())).append('=').append(urlEncode(entry.getValue()));
            }
        }
        return url.toString();
    }

    private static String urlEncode(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 统一挂凭据：2.x 的 token 放在 query（兼容旧行为），3.x 放请求头；
     * 3.x 还需要服务端身份头，否则管理接口一律 401/403。
     */
    private Request authorize(Request request, boolean v3) {
        if (v3 && notEmpty(identityKey) && notEmpty(identityValue)) {
            request.header(identityKey, identityValue);
        }
        if (v3 && accessToken != null && !accessToken.isEmpty()) {
            request.header(NacosConstants.HEADER_ACCESS_TOKEN, accessToken);
        }
        return request;
    }

    private Response httpGet(String path, Map<String, String> queryParams) throws Exception {
        boolean v3 = isV3();
        return httpClient.send(authorize(httpClient.buildRequest(buildUrl(path, queryParams, !v3)), v3)
                .method(HttpMethod.GET));
    }

    private Response httpWrite(String path, Map<String, Object> body, HttpMethod method) throws Exception {
        boolean v3 = isV3();
        Map<String, String> stringParams = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : body.entrySet()) {
            stringParams.put(entry.getKey(), String.valueOf(entry.getValue()));
        }
        return httpClient.send(authorize(httpClient.buildRequest(buildUrl(path, null, !v3)), v3)
                .method(method).params(stringParams));
    }

    private Response httpDelete(String path, Map<String, String> queryParams) throws Exception {
        boolean v3 = isV3();
        return httpClient.send(authorize(httpClient.buildRequest(buildUrl(path, queryParams, !v3)), v3)
                .method(HttpMethod.DELETE));
    }

    // ==================== 3.x 统一响应体 ====================

    /**
     * 3.x 统一返回 {code,message,data}：code 非 0 一律按失败抛出，并带上 Nacos 原文。
     */
    private Map<String, Object> v3Envelope(Response result, String action) throws Exception {
        String body = bodyOf(result);
        if (result == null || body == null || body.isEmpty()) {
            throw new IllegalStateException(action + "失败: Nacos 无响应");
        }
        if (result.getStatus() != 200) {
            throw new IllegalStateException(action + "失败(HTTP " + result.getStatus() + "): " + brief(body));
        }
        Map<String, Object> envelope;
        try {
            envelope = parseJsonObject(body);
        } catch (Exception e) {
            throw new IllegalStateException(action + "失败: Nacos 返回非 JSON 响应: " + brief(body), e);
        }
        if (envelope == null) {
            throw new IllegalStateException(action + "失败: Nacos 返回结构不符合预期: " + brief(body));
        }
        Object code = envelope.get("code");
        if (code == null) return envelope;
        int codeValue = code instanceof Number ? ((Number) code).intValue() : Integer.MIN_VALUE;
        if (codeValue != 0) throw new IllegalStateException(action + "失败: " + errorText(envelope));
        return envelope;
    }

    private Map<String, Object> v3DataMap(String path, Map<String, String> query, String action) throws Exception {
        return asMap(v3Envelope(httpGet(path, query), action).get("data"));
    }

    private List<Object> v3DataList(String path, Map<String, String> query, String action) throws Exception {
        Object data = v3Envelope(httpGet(path, query), action).get("data");
        if (data == null) return null;
        if (data instanceof List) return asList(data);
        throw new IllegalStateException(action + "失败: 返回结构不是列表: " + brief(String.valueOf(data)));
    }

    private String errorText(Map<String, Object> envelope) {
        String message = stringOf(envelope, "message");
        Object data = envelope.get("data");
        String detail = data == null || data instanceof Map || data instanceof List ? "" : String.valueOf(data);
        StringBuilder text = new StringBuilder(message.isEmpty() ? "未知错误" : message);
        if (!detail.isEmpty() && !"null".equalsIgnoreCase(detail) && !detail.equals(message)) {
            text.append(" (").append(detail).append(')');
        }
        String lower = (message + " " + detail).toLowerCase(Locale.ROOT);
        if (lower.contains("access denied") || lower.contains("401") || lower.contains("403")) {
            text.append("；").append(NacosConstants.ERROR_V3_AUTH_DENIED);
        }
        return text.toString();
    }

    /**
     * 3.x 用错误码表达"资源不存在"，这类错误在详情/实例查询里应转成空结果。
     */
    private static boolean isNotFound(Throwable e) {
        String message = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        return message.contains("not exist") || message.contains("not found") || message.contains("21008");
    }

    // ==================== 通用解析 ====================

    /**
     * 解析 JSON 对象。Nacos 3.2 的服务详情把 selector 的两个 type 字段同时序列化，
     * 出现重复键（{"type":"NoneSelector","type":"none"}），严格解析会直接失败；
     * 这里在首次解析失败后去掉同一对象内的重复键再试一次，业务字段仍保留后出现的值。
     */
    private Map<String, Object> parseJsonObject(String body) throws Exception {
        try {
            return asMap(json.fromJson(body, Object.class));
        } catch (Exception first) {
            String cleaned = dedupeKeys(body);
            if (cleaned.equals(body)) throw first;
            return asMap(json.fromJson(cleaned, Object.class));
        }
    }

    /**
     * 去掉同一 JSON 对象内的重复键（保留首次出现），数组与嵌套对象按正常结构递归处理。
     */
    private static String dedupeKeys(String json) {
        StringBuilder out = new StringBuilder(json.length());
        Deque<Set<String>> keysOfObject = new ArrayDeque<>();
        Deque<Boolean> objectScope = new ArrayDeque<>();
        boolean expectingKey = false;
        int index = 0;
        while (index < json.length()) {
            char c = json.charAt(index);
            if (c == '"') {
                int end = endOfString(json, index);
                String token = json.substring(index, end);
                if (!objectScope.isEmpty() && objectScope.peek() && expectingKey) {
                    int colon = skipWhitespace(json, end);
                    if (colon < json.length() && json.charAt(colon) == ':') {
                        Set<String> keys = keysOfObject.peek();
                        if (keys.contains(token)) {
                            // 重复键：连同值与相邻逗号一起丢弃
                            int valueStart = skipWhitespace(json, colon + 1);
                            int valueEnd = skipValue(json, valueStart);
                            int after = skipWhitespace(json, valueEnd);
                            if (after < json.length() && json.charAt(after) == ',') {
                                index = after + 1;
                            } else {
                                trimTrailingComma(out);
                                index = valueEnd;
                            }
                            expectingKey = true;
                            continue;
                        }
                        keys.add(token);
                        expectingKey = false;
                    }
                }
                out.append(token);
                index = end;
                continue;
            }
            if (c == '{') {
                objectScope.push(Boolean.TRUE);
                keysOfObject.push(new HashSet<String>());
                expectingKey = true;
            } else if (c == '[') {
                objectScope.push(Boolean.FALSE);
                keysOfObject.push(null);
                expectingKey = false;
            } else if (c == '}' || c == ']') {
                if (!objectScope.isEmpty()) {
                    objectScope.pop();
                    keysOfObject.pop();
                }
                expectingKey = false;
            } else if (c == ',' && !objectScope.isEmpty() && objectScope.peek()) {
                expectingKey = true;
            }
            out.append(c);
            index++;
        }
        return out.toString();
    }

    private static int endOfString(String json, int start) {
        int index = start + 1;
        while (index < json.length()) {
            char c = json.charAt(index);
            if (c == '\\') index += 2;
            else if (c == '"') return index + 1;
            else index++;
        }
        return json.length();
    }

    private static int skipWhitespace(String json, int index) {
        while (index < json.length() && Character.isWhitespace(json.charAt(index))) index++;
        return index;
    }

    /**
     * 跳过一个 JSON 值，返回其后的下标，用于丢弃重复键对应的内容。
     */
    private static int skipValue(String json, int start) {
        if (start >= json.length()) return json.length();
        char c = json.charAt(start);
        if (c == '"') return endOfString(json, start);
        if (c == '{' || c == '[') {
            char close = c == '{' ? '}' : ']';
            int depth = 0;
            int index = start;
            while (index < json.length()) {
                char ch = json.charAt(index);
                if (ch == '"') {
                    index = endOfString(json, index);
                    continue;
                }
                if (ch == c) depth++;
                else if (ch == close) {
                    depth--;
                    if (depth == 0) return index + 1;
                }
                index++;
            }
            return json.length();
        }
        int index = start;
        while (index < json.length() && ",}] \t\r\n".indexOf(json.charAt(index)) < 0) index++;
        return index;
    }

    private static void trimTrailingComma(StringBuilder out) {
        int index = out.length() - 1;
        while (index >= 0 && Character.isWhitespace(out.charAt(index))) index--;
        if (index >= 0 && out.charAt(index) == ',') out.deleteCharAt(index);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseMap(Response result) throws Exception {
        String body = bodyOf(result);
        if (body == null || body.isEmpty()) return null;
        Object parsed;
        try {
            parsed = json.fromJson(body, Object.class);
        } catch (Exception e) {
            throw new IllegalStateException("Nacos 返回非 JSON 响应(" + statusOf(result) + "): " + brief(body), e);
        }
        if (parsed instanceof Map) return (Map<String, Object>) parsed;
        throw new IllegalStateException("Nacos 返回结构不符合预期(" + statusOf(result) + "): " + brief(body));
    }

    private String bodyOf(Response result) {
        return result == null || result.getBody() == null ? null : new String(result.getBody());
    }

    private int statusOf(Response result) {
        return result == null ? -1 : result.getStatus();
    }

    private String brief(String body) {
        if (body == null) return "";
        String text = body.trim().replaceAll("\\s+", " ");
        return text.length() > 200 ? text.substring(0, 200) + "..." : text;
    }

    /**
     * 写操作统一判定：非 200 或 3.x 的 code 非 0 时抛出 Nacos 给出的原因
     * （如 "service is not empty"），而不是笼统的"返回结果不是 true"，用户才能按提示自助处理。
     */
    private boolean ok(Response result, String action) {
        if (result == null) throw new IllegalStateException(action + "失败: Nacos 无响应");
        String body = bodyOf(result);
        if (result.getStatus() != 200) {
            throw new IllegalStateException(action + "失败(HTTP " + result.getStatus() + "): " + brief(body));
        }
        Map<String, Object> envelope = null;
        if (body != null && body.trim().startsWith("{")) {
            try {
                envelope = asMap(json.fromJson(body, Object.class));
            } catch (Exception ignored) {
                // 非 JSON 的写响应按纯文本处理
            }
        }
        if (envelope != null && envelope.get("code") != null) {
            Object code = envelope.get("code");
            int codeValue = code instanceof Number ? ((Number) code).intValue() : Integer.MIN_VALUE;
            if (codeValue != 0) throw new IllegalStateException(action + "失败: " + errorText(envelope));
            return true;
        }
        // 2.x 写接口成功时按接口不同返回 true 或 ok（实例注册/服务删除返回 ok）
        String text = body == null ? "" : body.trim();
        return "true".equals(text) || "ok".equalsIgnoreCase(text);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : null;
    }

    @SuppressWarnings("unchecked")
    private List<Object> asList(Object value) {
        return value instanceof List ? (List<Object>) value : null;
    }

    private String stringOf(Map<String, Object> map, String key) {
        if (map == null) return "";
        Object value = map.get(key);
        return value == null ? "" : String.valueOf(value);
    }

    private int intOf(Object value) {
        if (value instanceof Number) return ((Number) value).intValue();
        if (value == null) return 0;
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
