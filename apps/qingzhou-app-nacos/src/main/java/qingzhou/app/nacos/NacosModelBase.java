package qingzhou.app.nacos;

import java.util.*;

import qingzhou.api.AppContext;
import qingzhou.api.ModelBase;
import qingzhou.http.client.HttpClient;
import qingzhou.json.Json;
import qingzhou.logger.Logger;

/**
 * Nacos 模型基类：收敛各模型共用的错误处理、id 解码与列表行投影，
 * 子类只保留与 Nacos API 的数据转换逻辑。
 */
public abstract class NacosModelBase extends ModelBase {

    /**
     * 取所属实例的连接：安装目录即实例身份，端口与凭据从该目录的配置推导，
     * 每次请求按当前配置重建，实例改了端口或轮换了密钥无需重启应用。
     */
    protected NacosApi getNacosApi() {
        AppContext context = getAppContext();
        String home = context.getDetectedPath();
        if (home == null || home.isEmpty()) {
            throw new IllegalStateException(NacosConstants.ERROR_INSTALL_NOT_FOUND);
        }
        NacosInstall install = NacosInstall.of(home);
        return new NacosApi(context.getService(HttpClient.class), context.getService(Json.class),
                install.serverAddr(), install.accessToken(), install.identityKey(), install.identityValue());
    }

    /**
     * 执行写操作：API 返回 false 或抛异常时统一按错误码上报。
     * 各模型 add/update/delete 的同一 try-catch 骨架收敛于此。
     */
    protected void writeOrFail(String errCode, String failMessage, WriteAction action) throws Exception {
        try {
            if (!action.run()) handleFailure(errCode, failMessage);
        } catch (Exception e) {
            handleFailure(errCode, e);
        }
    }

    protected interface WriteAction {
        boolean run() throws Exception;
    }

    protected void handleFailure(String operation, String errorMessage) throws Exception {
        throw new Exception(operation + "失败: " + errorMessage);
    }

    protected void handleFailure(String operation, Exception cause) throws Exception {
        throw new Exception(operation + "失败: " + cause.getMessage(), cause);
    }

    /**
     * 把查询结果按 listFields 投影为列表行。
     */
    protected List<String[]> toRows(List<Map<String, String>> items, String[] listFields) {
        List<String[]> rows = new ArrayList<>(items.size());
        for (Map<String, String> item : items) {
            String[] row = new String[listFields.length];
            for (int i = 0; i < listFields.length; i++) row[i] = item.getOrDefault(listFields[i], "");
            rows.add(row);
        }
        return rows;
    }

    protected String getOrDefault(String value, String defaultValue) {
        return value != null && !value.trim().isEmpty() ? value.trim() : defaultValue;
    }

    protected boolean isPublicNamespace(String namespaceId) {
        return namespaceId == null || namespaceId.isEmpty() || NacosConstants.PUBLIC_NAMESPACE.equals(namespaceId);
    }

    protected String getEffectiveNamespaceId(String namespaceId) {
        return isPublicNamespace(namespaceId) ? NacosConstants.EMPTY_NAMESPACE : namespaceId;
    }

    /**
     * 命名空间 id → 展示名。列表里直接显示 id 用户无法辨认，取不到名字时退回 id。
     */
    protected Map<String, String> namespaceNames(NacosApi api) {
        Map<String, String> names = new HashMap<>();
        try {
            List<?> namespaces = api.getNamespaces();
            if (namespaces != null) {
                for (Object item : namespaces) {
                    Map<String, Object> ns = asMap(item);
                    if (ns == null) continue;
                    names.put(String.valueOf(ns.getOrDefault("namespace", "")),
                            String.valueOf(ns.getOrDefault("namespaceShowName", "")));
                }
            }
        } catch (Exception e) {
            logError("Nacos namespace query failed", e);
        }
        return names;
    }

    protected String namespaceLabel(String namespaceId, Map<String, String> names) {
        if (isPublicNamespace(namespaceId)) return NacosConstants.PUBLIC_NAMESPACE;
        String name = names.get(namespaceId);
        return name == null || name.isEmpty() ? namespaceId : name;
    }

    @SuppressWarnings("unchecked")
    protected Map<String, Object> asMap(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : null;
    }

    @SuppressWarnings("unchecked")
    protected List<Object> asList(Object value) {
        return value instanceof List ? (List<Object>) value : null;
    }

    protected String stringOf(Map<String, Object> map, String key) {
        if (map == null) return "";
        Object value = map.get(key);
        return value == null ? "" : String.valueOf(value);
    }

    protected void logError(String message, Throwable e) {
        // 契约适配：Logger 服务可能未注册，不可因此中断主流程
        Logger logger = getAppContext().getService(Logger.class);
        if (logger != null) logger.error(message, e);
    }
}
