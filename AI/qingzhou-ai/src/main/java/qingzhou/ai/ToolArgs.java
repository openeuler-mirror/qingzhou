package qingzhou.ai;

/**
 * AI 工具运行时入参的轻量解析助手，供各 ToolService 共用，避免各自复制 trim/parse 逻辑。
 * 与 {@link ToolParameterParser}（解析参数定义/schema）不同，这里解析的是调用时传入的实参值。
 */
public final class ToolArgs {
    private ToolArgs() {
    }

    /**
     * 转字符串并去除首尾空白；null 或空白返回 null。
     */
    public static String text(Object value) {
        if (value == null) return null;
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    /**
     * 解析为 Long；非数字或空白返回 null。
     */
    public static Long longArg(Object value) {
        if (value instanceof Number) return ((Number) value).longValue();
        String text = text(value);
        if (text == null) return null;
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 解析为 long；非数字或空白返回 defaultValue。
     */
    public static long longArg(Object value, long defaultValue) {
        Long parsed = longArg(value);
        return parsed == null ? defaultValue : parsed;
    }
}