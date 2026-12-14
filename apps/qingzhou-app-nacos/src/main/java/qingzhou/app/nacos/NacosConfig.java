package qingzhou.app.nacos;

import java.util.*;

import qingzhou.api.InputType;
import qingzhou.api.action.*;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;

@Model(code = "nacos-config", order = 3, icon = "Setting",
        name = {"配置列表", "en:Config Management"}, info = {"Nacos配置管理中心", "en:Nacos Configuration Management"})
public class NacosConfig extends NacosModelBase implements Page, Show, Add, Update, Delete {

    @ModelField(id = true, name = {"记录标识", "en:Record Id"}, info = {"由命名空间、分组与 Data Id 编码而成，供详情与写操作定位", "en:Encoded locator of namespace/group/dataId"})
    public String id;
    @ModelField(name = {"命名空间", "en:Namespace"}, info = {"列表显示命名空间名称；新增时可填命名空间 ID 或名称，留空为 public", "en:Namespace id or name, empty means public"}, list = true, show = true, add = true, search = true)
    public String namespace;
    @ModelField(name = {"Data Id", "en:Data ID"}, info = {"配置的唯一标识", "en:Unique data id"}, list = true, add = true, update = false, required = true, search = true)
    public String dataId;
    @ModelField(name = {"分组", "en:Group"}, info = {"配置分组，默认 DEFAULT_GROUP", "en:Config group"}, list = true, show = true, add = true, update = true, required = true)
    public String group = NacosConstants.DEFAULT_GROUP;
    @ModelField(name = {"配置格式", "en:Type"}, info = {"配置内容格式", "en:Config content type"}, list = true, show = true, add = true, update = true, input_type = InputType.select, options = {"text", "json", "xml", "yaml", "html", "properties"})
    public String type;
    @ModelField(name = {"归属应用", "en:Belong App"}, info = {"配置归属的应用名", "en:Owner application"}, list = true, show = true, add = false, update = false)
    public String belongApp;
    @ModelField(name = {"MD5", "en:MD5"}, info = {"配置内容摘要", "en:Content digest"}, show = true, add = false, update = false)
    public String md5;
    @ModelField(name = {"内容", "en:Content"}, info = {"配置正文", "en:Config content"}, show = true, add = true, update = true, input_type = InputType.textarea, required = true)
    public String content;

    @Override
    public List<String[]> page(int pageNum, int pageSize, Map<String, String> query, String[] listFields) {
        try {
            NacosApi nacosApi = getNacosApi();
            Map<String, String> names = namespaceNames(nacosApi);
            String tenant = resolveNamespace(query.get("namespace"), names);
            Map<String, Object> data = nacosApi.getConfigs(pageNum, pageSize, tenant, query.get("dataId"), query.get("group"));
            List<Object> configs = asList(data == null ? null : data.get("pageItems"));

            List<Map<String, String>> items = new ArrayList<>();
            if (configs != null) {
                for (Object configObj : configs) {
                    Map<String, Object> config = asMap(configObj);
                    if (config == null) continue;
                    String configTenant = stringOf(config, "tenant");
                    String configGroup = stringOf(config, "group");
                    String configDataId = stringOf(config, "dataId");

                    Map<String, String> info = new LinkedHashMap<>();
                    info.put("id", NacosLocator.encode(configTenant, configGroup, configDataId));
                    info.put("namespace", namespaceLabel(configTenant, names));
                    info.put("dataId", configDataId);
                    info.put("group", configGroup);
                    info.put("type", stringOf(config, "type"));
                    info.put("belongApp", stringOf(config, "appName"));
                    items.add(info);
                }
            }
            return toRows(items, listFields);
        } catch (Exception e) {
            logError("Nacos config query failed", e);
            return Collections.emptyList();
        }
    }

    @Override
    public int total(Map<String, String> query) {
        try {
            NacosApi nacosApi = getNacosApi();
            Map<String, String> names = namespaceNames(nacosApi);
            String tenant = resolveNamespace(query == null ? null : query.get("namespace"), names);
            Map<String, Object> data = nacosApi.getConfigs(1, 1, tenant, null, null);
            Object total = data == null ? null : data.get("totalCount");
            return total instanceof Number ? ((Number) total).intValue() : 0;
        } catch (Exception e) {
            logError("Nacos config count failed", e);
            return 0;
        }
    }

    @Override
    public boolean contains(String id) {
        try {
            String[] locator = NacosLocator.decode(id, 3);
            Map<String, Object> info = getNacosApi().getConfigInfo(locator[2], locator[1], locator[0]);
            return info != null && !info.isEmpty() && locator[2].equals(stringOf(info, "dataId"));
        } catch (Exception e) {
            logError("Nacos config query failed", e);
            return false;
        }
    }

    @Override
    public Map<String, String> show(String id) {
        String[] locator = NacosLocator.decode(id, 3);
        String tenant = locator[0];
        String group = locator[1];
        String dataId = locator[2];

        Map<String, String> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("dataId", dataId);
        result.put("group", group);
        try {
            NacosApi nacosApi = getNacosApi();
            result.put("namespace", namespaceLabel(tenant, namespaceNames(nacosApi)));
            Map<String, Object> info = nacosApi.getConfigInfo(dataId, group, tenant);
            // 正文优先取专用接口；刚发布时该接口可能短暂 404，退回 show=all 的库内正文
            String content = nacosApi.getConfigContent(dataId, group, tenant);
            if (content == null || content.isEmpty()) content = stringOf(info, "content");
            if (content != null) result.put("content", content);
            if (info != null) {
                if (result.get("type") == null || result.get("type").isEmpty()) result.put("type", stringOf(info, "type"));
                result.put("md5", stringOf(info, "md5"));
                result.put("belongApp", stringOf(info, "appName"));
            }
        } catch (Exception e) {
            logError("Nacos config query failed", e);
        }
        return result;
    }

    @Override
    public void add(Map<String, String> data) throws Exception {
        String dataId = getOrDefault(data.get("dataId"), null);
        if (dataId == null) throw new Exception("Data Id 不能为空");
        String group = getOrDefault(data.get("group"), NacosConstants.DEFAULT_GROUP);
        String content = data.get("content");
        String type = getOrDefault(data.get("type"), NacosConstants.DEFAULT_CONFIG_TYPE);
        NacosApi nacosApi = getNacosApi();
        String tenant = resolveNamespace(data.get("namespace"), namespaceNames(nacosApi));
        writeOrFail(NacosConstants.ERROR_CONFIG_PUBLISH_FAILED, "返回结果不是 true",
                () -> nacosApi.publishConfig(dataId, group, content, type, tenant));
    }

    @Override
    public void update(String id, Map<String, String> data) throws Exception {
        String[] locator = NacosLocator.decode(id, 3);
        String content = data.get("content");
        if (content == null) throw new Exception("配置内容不能为空");
        String type = getOrDefault(data.get("type"), NacosConstants.DEFAULT_CONFIG_TYPE);
        String group = getOrDefault(data.get("group"), locator[1]);
        NacosApi nacosApi = getNacosApi();
        writeOrFail(NacosConstants.ERROR_CONFIG_UPDATE_FAILED, "返回结果不是 true",
                () -> nacosApi.publishConfig(locator[2], group, content, type, locator[0]));
    }

    @Override
    public void delete(String id) throws Exception {
        String[] locator = NacosLocator.decode(id, 3);
        NacosApi nacosApi = getNacosApi();
        writeOrFail(NacosConstants.ERROR_CONFIG_DELETE_FAILED, "返回结果不是 true",
                () -> nacosApi.deleteConfig(locator[2], locator[1], locator[0]));
    }

    /**
     * 命名空间入参兼容 ID 与名称：用户既能贴 UUID，也能按列表里看到的名称填写。
     */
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
