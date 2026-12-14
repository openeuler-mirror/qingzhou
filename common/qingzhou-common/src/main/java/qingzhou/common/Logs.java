package qingzhou.common;

import java.util.regex.Pattern;

/**
 * 入日志前的文本净化：请求来源的字段不可信，控制字符可在日志中伪造整行（日志注入）或污染检索。
 * 平台各日志出口共用这一份实现与同一份转义规则；{@code String.replaceAll} 每次调用都会重新编译正则，故此处预编译。
 */
public final class Logs {
    private static final Pattern CONTROL_CHARS = Pattern.compile("\\p{Cntrl}");
    private static final String NULL_TEXT = "null";

    private Logs() {
    }

    /**
     * 清洗控制字符（含 CR/LF）为 "?"；null 输出 "null"，与字符串拼接时的既有日志文案一致。
     */
    public static String sanitize(String value) {
        return value == null ? NULL_TEXT : CONTROL_CHARS.matcher(value).replaceAll("?");
    }

    /**
     * 先按字符数截断再清洗：超长字段（参数、远端报文）入日志前收敛，避免单条日志被无限撑大。
     */
    public static String sanitize(String value, int maxChars) {
        if (value == null) return NULL_TEXT;
        return CONTROL_CHARS.matcher(value.length() > maxChars ? value.substring(0, maxChars) : value)
                .replaceAll("?");
    }
}
