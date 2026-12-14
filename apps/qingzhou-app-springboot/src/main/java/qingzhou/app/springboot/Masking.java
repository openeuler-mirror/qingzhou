package qingzhou.app.springboot;

import java.util.regex.Pattern;

/**
 * 诊断数据脱敏：系统属性、环境变量、JVM 参数与 MBean 属性常含数据库口令、Token 等，
 * 展示前按 key 名与 {@code password=xxx} 形式的值统一遮蔽，避免敏感信息进入响应体。
 */
final class Masking {
    private static final String MASK = "******";
    private static final Pattern SENSITIVE_KEY = Pattern.compile(
            "(?i).*(password|passwd|pwd|secret|token|credential|access[._-]?key|private[._-]?key).*");
    private static final Pattern SENSITIVE_ASSIGNMENT = Pattern.compile(
            "(?i)((?:password|passwd|pwd|secret|token|credential|access[._-]?key|private[._-]?key)\\s*[=:]\\s*)(\\S+)");
    private static final Pattern SENSITIVE_JSON = Pattern.compile(
            "(?i)(\"[^\"]*(?:password|passwd|pwd|secret|token|credential|access[._-]?key|private[._-]?key)[^\"]*\"\\s*:\\s*)\"[^\"]*\"");

    private Masking() {
    }

    static String value(String key, String value) {
        if (value == null) return null;
        if (key != null && SENSITIVE_KEY.matcher(key).matches()) return MASK;
        return SENSITIVE_ASSIGNMENT.matcher(value).replaceAll("$1" + MASK);
    }

    /**
     * 单个 JVM 参数：{@code -Ddb.password=xxx} 之类的赋值同样遮蔽。
     */
    static String argument(String argument) {
        return argument == null ? null : SENSITIVE_ASSIGNMENT.matcher(argument).replaceAll("$1" + MASK);
    }

    static String json(String json) {
        return json == null ? null : SENSITIVE_JSON.matcher(json).replaceAll("$1\"" + MASK + "\"");
    }
}
