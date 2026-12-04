package qingzhou.app.springboot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.management.MBeanAttributeInfo;
import javax.management.MBeanInfo;
import javax.management.MBeanOperationInfo;
import javax.management.MBeanParameterInfo;
import javax.management.MBeanServerConnection;
import javax.management.ObjectName;
import javax.management.openmbean.CompositeData;
import javax.management.openmbean.TabularData;

import qingzhou.api.InputType;
import qingzhou.api.action.Show;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;
import qingzhou.json.Json;

/** MBean 浏览：定位框架/连接池/内嵌容器等注册的 MBean 与属性，排查配置与运行时状态。 */
@Model(code = "mbean", menu = "diagnose", order = 2, icon = "Grid",
        name = {"MBean 浏览", "en:MBeans"},
        info = {"列出目标 JVM 注册的全部 MBean，并查看其属性与操作", "en:Browse all MBeans, attributes and operations"})
public class MBeans extends SpringBootListModel implements Show {
    private static final int MAX_VALUE_LENGTH = 4000;
    private static final int MAX_DEPTH = 3;

    @ModelField(id = true, list = true, name = {"序号", "en:Index"}, info = {"稳定排序后的序号", "en:Index in sorted order"})
    public String id;
    @ModelField(name = {"域", "en:Domain"}, info = {"MBean 域", "en:MBean domain"}, list = true, search = true)
    public String domain;
    @ModelField(name = {"名称", "en:Name"}, info = {"MBean ObjectName", "en:MBean ObjectName"}, list = true, search = true)
    public String name;
    @ModelField(name = {"属性", "en:Attributes"}, info = {"可读属性 JSON（敏感项已脱敏）", "en:Readable attributes as JSON, secrets masked"}, show = true, input_type = InputType.textarea)
    public String attributes;
    @ModelField(name = {"操作", "en:Operations"}, info = {"MBean 暴露的操作签名", "en:MBean operation signatures"}, show = true, input_type = InputType.textarea)
    public String operations;

    @Override
    protected List<Map<String, String>> loadData() throws Exception {
        return read((server, properties, pid) -> rows(server));
    }

    @Override
    protected String idKey() {
        return "id";
    }

    @Override
    public Map<String, String> show(String id) throws Exception {
        int index;
        try {
            index = Integer.parseInt(id);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("非法的 MBean 序号: " + id, e);
        }
        return read((server, properties, pid) -> {
            List<ObjectName> names = sortedNames(server);
            if (index < 0 || index >= names.size()) return null;
            ObjectName objectName = names.get(index);
            MBeanInfo info = server.getMBeanInfo(objectName);
            Map<String, String> row = new LinkedHashMap<>();
            row.put("id", String.valueOf(index));
            row.put("domain", objectName.getDomain());
            row.put("name", objectName.getCanonicalName());
            row.put("attributes", attributesJson(server, objectName, info.getAttributes()));
            row.put("operations", operationsText(info.getOperations()));
            return row;
        });
    }

    private static List<Map<String, String>> rows(MBeanServerConnection server) throws Exception {
        List<ObjectName> names = sortedNames(server);
        List<Map<String, String>> rows = new ArrayList<>();
        for (int i = 0; i < names.size(); i++) {
            ObjectName objectName = names.get(i);
            Map<String, String> row = new LinkedHashMap<>();
            row.put("id", String.valueOf(i));
            row.put("domain", objectName.getDomain());
            row.put("name", objectName.getCanonicalName());
            rows.add(row);
        }
        return rows;
    }

    private static List<ObjectName> sortedNames(MBeanServerConnection server) throws Exception {
        Set<ObjectName> names = Diagnostics.names(server, "*:*");
        List<ObjectName> sorted = new ArrayList<>(names);
        sorted.sort(Comparator.comparing(ObjectName::getCanonicalName));
        return sorted;
    }

    private String attributesJson(MBeanServerConnection server, ObjectName objectName, MBeanAttributeInfo[] attributes)
            throws Exception {
        Json json = getAppContext().getService(Json.class);
        if (json == null) throw new IllegalStateException("平台未提供 JSON 服务，无法展示 MBean 属性");

        Map<String, Object> values = new LinkedHashMap<>();
        for (MBeanAttributeInfo attribute : attributes) {
            if (!attribute.isReadable()) continue;
            try {
                values.put(attribute.getName(), readable(server.getAttribute(objectName, attribute.getName()), 0));
            } catch (Exception e) {
                // 单个属性读取失败不影响其余属性展示
                values.put(attribute.getName(), "<读取失败: " + e.getMessage() + ">");
            }
        }
        return Masking.json(json.toJson(values));
    }

    private static String operationsText(MBeanOperationInfo[] operations) {
        StringBuilder text = new StringBuilder();
        for (MBeanOperationInfo operation : operations) {
            text.append(operation.getReturnType()).append(' ').append(operation.getName()).append('(');
            MBeanParameterInfo[] parameters = operation.getSignature();
            for (int i = 0; i < parameters.length; i++) {
                if (i > 0) text.append(", ");
                text.append(parameters[i].getType()).append(' ').append(parameters[i].getName());
            }
            text.append(")\n");
        }
        return text.toString();
    }

    private static Object readable(Object value, int depth) {
        if (value == null) return null;
        if (depth >= MAX_DEPTH) return truncate(String.valueOf(value));
        if (value instanceof CompositeData) {
            CompositeData data = (CompositeData) value;
            Map<String, Object> map = new LinkedHashMap<>();
            for (String key : data.getCompositeType().keySet()) {
                map.put(key, readable(data.get(key), depth + 1));
            }
            return map;
        }
        if (value instanceof TabularData) {
            List<Object> rows = new ArrayList<>();
            for (Object row : ((TabularData) value).values()) {
                rows.add(readable(row, depth + 1));
            }
            return rows;
        }
        if (value instanceof Map) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                map.put(String.valueOf(entry.getKey()), readable(entry.getValue(), depth + 1));
            }
            return map;
        }
        if (value.getClass().isArray()) {
            int length = java.lang.reflect.Array.getLength(value);
            List<Object> list = new ArrayList<>();
            for (int i = 0; i < length && i < 200; i++) {
                list.add(readable(java.lang.reflect.Array.get(value, i), depth + 1));
            }
            return list;
        }
        if (value instanceof Number || value instanceof Boolean) return value;
        return truncate(String.valueOf(value));
    }

    private static String truncate(String value) {
        return value.length() <= MAX_VALUE_LENGTH ? value
                : value.substring(0, MAX_VALUE_LENGTH) + "...(截断)";
    }
}
