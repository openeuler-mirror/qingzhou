package qingzhou.app.springboot;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.management.MBeanServerConnection;
import javax.management.openmbean.CompositeData;
import javax.management.openmbean.TabularData;

import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;

/** 系统属性与环境变量：核对目标进程实际生效的配置；口令、Token 等敏感项已脱敏。 */
@Model(code = "properties", menu = "diagnose", order = 3, icon = "Document",
        name = {"系统属性", "en:Properties"},
        info = {"目标进程的系统属性与环境变量（Linux 读取 /proc，敏感项已脱敏）", "en:System properties and environment, secrets masked"})
public class SpringBootProperties extends SpringBootListModel {

    @ModelField(name = {"来源", "en:Source"}, info = {"系统属性或环境变量", "en:System property or environment variable"}, list = true, search = true)
    public String source;
    @ModelField(name = {"名称", "en:Key"}, info = {"属性名或变量名", "en:Property or variable name"}, list = true, search = true)
    public String key;
    @ModelField(name = {"值", "en:Value"}, info = {"属性值，敏感项显示为 ******", "en:Value, secrets shown as ******"}, list = true, search = true)
    public String value;

    @Override
    protected List<Map<String, String>> loadData() throws Exception {
        return read((server, properties, pid) -> rows(server, pid));
    }

    @Override
    protected String idKey() {
        return "key";
    }

    private static List<Map<String, String>> rows(MBeanServerConnection server, String pid) {
        List<Map<String, String>> rows = new ArrayList<>();
        for (Map.Entry<String, String> entry : systemProperties(server).entrySet()) {
            rows.add(row("系统属性", entry.getKey(), entry.getValue()));
        }
        for (Map.Entry<String, String> entry : environment(pid).entrySet()) {
            rows.add(row("环境变量", entry.getKey(), entry.getValue()));
        }
        rows.sort(Comparator.comparing((Map<String, String> row) -> row.get("source"))
                .thenComparing(row -> row.get("key")));
        return rows;
    }

    private static Map<String, String> systemProperties(MBeanServerConnection server) {
        Map<String, String> properties = new LinkedHashMap<>();
        Object raw = Diagnostics.raw(server, Diagnostics.RUNTIME, "SystemProperties");
        if (raw instanceof TabularData) {
            for (Object row : ((TabularData) raw).values()) {
                if (!(row instanceof CompositeData)) continue;
                CompositeData data = (CompositeData) row;
                Object key = data.get("key");
                Object value = data.get("value");
                if (key != null) properties.put(String.valueOf(key), value == null ? "" : String.valueOf(value));
            }
        } else if (raw instanceof Map) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) raw).entrySet()) {
                properties.put(String.valueOf(entry.getKey()), entry.getValue() == null ? "" : String.valueOf(entry.getValue()));
            }
        }
        return properties;
    }

    /** 环境变量仅在 Linux 可通过 /proc/<pid>/environ 读取，其他平台返回空。 */
    private static Map<String, String> environment(String pid) {
        Map<String, String> environment = new LinkedHashMap<>();
        File environ = new File("/proc/" + pid + "/environ");
        if (!environ.isFile()) return environment;
        try {
            String content = new String(Files.readAllBytes(environ.toPath()), StandardCharsets.UTF_8);
            for (String entry : content.split("\u0000")) {
                int equals = entry.indexOf('=');
                if (equals > 0) {
                    environment.put(entry.substring(0, equals), entry.substring(equals + 1));
                }
            }
        } catch (Exception e) {
            // 权限不足等情况下读不到环境变量，返回空列表；系统属性仍正常展示
        }
        return environment;
    }

    private static Map<String, String> row(String source, String key, String value) {
        Map<String, String> row = new LinkedHashMap<>();
        row.put("source", source);
        row.put("key", key);
        row.put("value", Masking.value(key, value));
        return row;
    }
}
