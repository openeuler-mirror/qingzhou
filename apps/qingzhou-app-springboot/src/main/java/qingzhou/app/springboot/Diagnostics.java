package qingzhou.app.springboot;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.management.MBeanServerConnection;
import javax.management.ObjectName;
import javax.management.openmbean.CompositeData;

/** JMX 采集辅助：JDK 自带 java.lang MBean 与 HotSpot DiagnosticCommand 的只读访问。 */
final class Diagnostics {
    static final String DIAGNOSTIC_COMMAND = "com.sun.management:type=DiagnosticCommand";
    static final String RUNTIME = "java.lang:type=Runtime";
    static final String MEMORY = "java.lang:type=Memory";
    static final String THREADING = "java.lang:type=Threading";
    static final String CLASS_LOADING = "java.lang:type=ClassLoading";
    static final String OS = "java.lang:type=OperatingSystem";

    private Diagnostics() {
    }

    static Object raw(MBeanServerConnection server, String mbean, String attribute) {
        try {
            return server.getAttribute(new ObjectName(mbean), attribute);
        } catch (Exception e) {
            // 不同 JDK 版本暴露的属性集合不同，缺失属性按无值处理
            return null;
        }
    }

    static String text(MBeanServerConnection server, String mbean, String attribute) {
        Object value = raw(server, mbean, attribute);
        return value == null ? null : String.valueOf(value);
    }

    static Long longAttr(MBeanServerConnection server, String mbean, String attribute) {
        Object value = raw(server, mbean, attribute);
        if (value instanceof Number) return ((Number) value).longValue();
        if (value instanceof String && isNumber((String) value)) return Long.parseLong((String) value);
        return null;
    }

    static Double doubleAttr(MBeanServerConnection server, String mbean, String attribute) {
        Object value = raw(server, mbean, attribute);
        return value instanceof Number ? ((Number) value).doubleValue() : null;
    }

    /** 内存区使用量（init/used/committed/max，单位字节）；属性缺失返回 null，max 为 -1 表示未定义。 */
    static Map<String, Long> usage(MBeanServerConnection server, String mbean, String attribute) {
        Object value = raw(server, mbean, attribute);
        if (!(value instanceof CompositeData)) return null;
        CompositeData data = (CompositeData) value;
        Map<String, Long> usage = new LinkedHashMap<>();
        for (String key : new String[]{"init", "used", "committed", "max"}) {
            Object item = data.get(key);
            if (item instanceof Number) usage.put(key, ((Number) item).longValue());
        }
        return usage;
    }

    static Set<ObjectName> names(MBeanServerConnection server, String pattern) throws Exception {
        return server.queryNames(new ObjectName(pattern), null);
    }

    /** 执行 HotSpot DiagnosticCommand，返回文本；非 HotSpot 缺少该 MBean 时给出明确错误。 */
    static String diagnostic(MBeanServerConnection server, String operation, String... options) throws Exception {
        try {
            Object result = server.invoke(new ObjectName(DIAGNOSTIC_COMMAND), operation,
                    new Object[]{options}, new String[]{"[Ljava.lang.String;"});
            return result == null ? "" : String.valueOf(result);
        } catch (javax.management.InstanceNotFoundException e) {
            throw new IllegalStateException("目标 JVM 未提供 DiagnosticCommand（仅 HotSpot 支持该诊断能力）", e);
        }
    }

    static CompositeData[] threadInfos(MBeanServerConnection server) throws Exception {
        Object value = server.invoke(new ObjectName(THREADING), "dumpAllThreads",
                new Object[]{Boolean.TRUE, Boolean.FALSE}, new String[]{"boolean", "boolean"});
        return value instanceof CompositeData[] ? (CompositeData[]) value : new CompositeData[0];
    }

    static Set<Long> deadlockedThreadIds(MBeanServerConnection server) {
        try {
            Object value = server.invoke(new ObjectName(THREADING), "findDeadlockedThreads",
                    new Object[0], new String[0]);
            Set<Long> ids = new HashSet<>();
            if (value instanceof long[]) {
                for (long id : (long[]) value) ids.add(id);
            }
            return ids;
        } catch (Exception e) {
            // 老版本或非 HotSpot 可能不支持，按无死锁处理
            return Collections.emptySet();
        }
    }

    static long threadCpuTimeMs(MBeanServerConnection server, long threadId) {
        try {
            Object value = server.invoke(new ObjectName(THREADING), "getThreadCpuTime",
                    new Object[]{threadId}, new String[]{"long"});
            if (value instanceof Number) {
                long nanos = ((Number) value).longValue();
                if (nanos > 0) return nanos / 1_000_000;
            }
        } catch (Exception ignored) {
            // CPU 时间统计在部分平台不可用
        }
        return -1;
    }

    static String compositeText(CompositeData data, String key) {
        if (data == null || !data.getCompositeType().containsKey(key)) return null;
        Object value = data.get(key);
        return value == null ? null : String.valueOf(value);
    }

    static Long compositeLong(CompositeData data, String key) {
        if (data == null || !data.getCompositeType().containsKey(key)) return null;
        Object value = data.get(key);
        return value instanceof Number ? ((Number) value).longValue() : null;
    }

    static String mb(long bytes) {
        return String.format(Locale.ROOT, "%.2f", bytes / 1024.0 / 1024.0);
    }

    static String percent(double load) {
        return String.format(Locale.ROOT, "%.2f", load * 100);
    }

    static List<String> lines(String text) {
        List<String> lines = new ArrayList<>();
        if (text == null) return lines;
        for (String line : text.split("\\R")) {
            if (!line.trim().isEmpty()) lines.add(line.trim());
        }
        return lines;
    }

    static String join(Object array) {
        if (!(array instanceof Object[])) return null;
        List<String> values = new ArrayList<>();
        for (Object item : (Object[]) array) {
            if (item != null) values.add(String.valueOf(item));
        }
        return String.join(", ", values);
    }

    private static boolean isNumber(String value) {
        if (value.isEmpty()) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!Character.isDigit(c) && c != '-') return false;
        }
        return true;
    }
}
