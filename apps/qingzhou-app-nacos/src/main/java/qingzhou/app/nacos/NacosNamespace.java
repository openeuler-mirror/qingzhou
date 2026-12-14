package qingzhou.app.nacos;

import java.util.*;

import qingzhou.api.InputType;
import qingzhou.api.action.*;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;

@Model(code = "nacos-namespace", order = 4, icon = "FolderOpened",
        name = {"命名空间", "en:Namespace Management"}, info = {"Nacos命名空间管理", "en:Nacos Namespace Management"})
public class NacosNamespace extends NacosModelBase implements Page, Show, Add, Update, Delete {

    @ModelField(name = {"命名空间名称", "en:Namespace Name"}, info = {"展示名", "en:Display name"}, list = true, required = true)
    public String namespaceShowName;
    @ModelField(id = true, name = {"命名空间ID", "en:Namespace ID"}, info = {"唯一标识，public 为默认空间", "en:Namespace id"}, list = true)
    public String namespace;
    @ModelField(name = {"描述", "en:Description"}, info = {"命名空间说明", "en:Description"}, list = true, required = true, input_type = InputType.textarea)
    public String namespaceDesc;
    @ModelField(name = {"配置数", "en:Config Count"}, info = {"该空间下的配置条数", "en:Config count"}, list = true, update = false, add = false)
    public String configCount;
    @ModelField(name = {"配额", "en:Quota"}, info = {"配置数量上限", "en:Config quota"}, show = true, add = false, update = false)
    public String quota;
    @ModelField(name = {"类型", "en:Type"}, info = {"0=全局，2=自定义", "en:0 global, 2 custom"}, show = true, add = false, update = false)
    public String type;

    @Override
    public List<String[]> page(int pageNum, int pageSize, Map<String, String> query, String[] listFields) {
        try {
            List<Object> namespaces = getNacosApi().getNamespaces();
            List<Map<String, String>> items = new ArrayList<>();
            if (namespaces != null) {
                for (Object namespaceObj : namespaces) {
                    Map<String, Object> ns = asMap(namespaceObj);
                    if (ns == null) continue;
                    Map<String, String> info = new LinkedHashMap<>();
                    info.put("namespace", idOf(ns));
                    info.put("namespaceShowName", stringOf(ns, "namespaceShowName"));
                    // 兼容旧版本 Nacos 返回的 description 字段
                    String desc = stringOf(ns, "namespaceDesc");
                    info.put("namespaceDesc", desc.isEmpty() ? stringOf(ns, "description") : desc);
                    info.put("configCount", getOrDefault(stringOf(ns, "configCount"), "0"));
                    items.add(info);
                }
            }
            return toRows(items, listFields);
        } catch (Exception e) {
            logError("Nacos namespace query failed", e);
            return Collections.emptyList();
        }
    }

    @Override
    public int total(Map<String, String> query) {
        try {
            List<Object> namespaces = getNacosApi().getNamespaces();
            return namespaces != null ? namespaces.size() : 0;
        } catch (Exception e) {
            logError("Nacos namespace query failed", e);
            return 0;
        }
    }

    @Override
    public boolean contains(String id) {
        try {
            List<Object> namespaces = getNacosApi().getNamespaces();
            if (namespaces != null) {
                for (Object namespaceObj : namespaces) {
                    Map<String, Object> ns = asMap(namespaceObj);
                    if (ns != null && realId(id).equals(stringOf(ns, "namespace"))) return true;
                }
            }
        } catch (Exception e) {
            logError("Nacos namespace query failed", e);
        }
        return false;
    }

    @Override
    public Map<String, String> show(String id) {
        Map<String, String> result = new LinkedHashMap<>();
        result.put("namespace", id);
        try {
            List<Object> namespaces = getNacosApi().getNamespaces();
            if (namespaces != null) {
                for (Object namespaceObj : namespaces) {
                    Map<String, Object> ns = asMap(namespaceObj);
                    if (ns == null || !realId(id).equals(stringOf(ns, "namespace"))) continue;
                    result.put("namespaceShowName", stringOf(ns, "namespaceShowName"));
                    String desc = stringOf(ns, "namespaceDesc");
                    result.put("namespaceDesc", desc.isEmpty() ? stringOf(ns, "description") : desc);
                    result.put("configCount", getOrDefault(stringOf(ns, "configCount"), "0"));
                    result.put("quota", stringOf(ns, "quota"));
                    result.put("type", typeLabel(stringOf(ns, "type")));
                    break;
                }
            }
        } catch (Exception e) {
            logError("Nacos namespace query failed", e);
        }
        return result;
    }

    @Override
    public void add(Map<String, String> data) throws Exception {
        String name = getOrDefault(data.get("namespaceShowName"), null);
        if (name == null) throw new Exception("命名空间名称不能为空");
        String namespaceId = realId(data.get("namespace"));
        String desc = data.get("namespaceDesc");
        NacosApi nacosApi = getNacosApi();
        writeOrFail(NacosConstants.ERROR_NAMESPACE_CREATE_FAILED, "返回结果不是 true",
                () -> nacosApi.createNamespace(namespaceId, name, desc));
    }

    @Override
    public void update(String id, Map<String, String> data) throws Exception {
        if (isPublicNamespace(realId(id))) throw new Exception(NacosConstants.ERROR_PUBLIC_NAMESPACE_READONLY);
        if (!contains(id)) throw new Exception(NacosConstants.ERROR_NAMESPACE_NOT_EXISTS);
        String name = getOrDefault(data.get("namespaceShowName"), null);
        if (name == null) throw new Exception("命名空间名称不能为空");
        String desc = data.get("namespaceDesc");
        NacosApi nacosApi = getNacosApi();
        String namespaceId = realId(id);
        writeOrFail(NacosConstants.ERROR_NAMESPACE_UPDATE_FAILED, "返回结果不是 true",
                () -> nacosApi.updateNamespace(namespaceId, name, desc != null ? desc.trim() : null));
    }

    @Override
    public void delete(String id) throws Exception {
        if (isPublicNamespace(realId(id))) throw new Exception(NacosConstants.ERROR_PUBLIC_NAMESPACE_READONLY);
        NacosApi nacosApi = getNacosApi();
        String namespaceId = realId(id);
        writeOrFail(NacosConstants.ERROR_NAMESPACE_DELETE_FAILED, "返回结果不是 true",
                () -> nacosApi.deleteNamespace(namespaceId));
    }

    /**
     * 默认命名空间在 Nacos 里的 id 是空串，列表里按 public 展示，进入详情后再还原成空串。
     */
    private String idOf(Map<String, Object> ns) {
        String id = stringOf(ns, "namespace");
        return id.isEmpty() ? NacosConstants.PUBLIC_NAMESPACE : id;
    }

    private String realId(String id) {
        String value = id == null ? "" : id.trim();
        return NacosConstants.PUBLIC_NAMESPACE.equals(value) ? NacosConstants.EMPTY_NAMESPACE : value;
    }

    /**
     * 类型取值来自 Nacos 的 namespace type：0 为全局、2 为自定义，其余原样展示。
     */
    private String typeLabel(String type) {
        return type == null ? "" : type;
    }
}
