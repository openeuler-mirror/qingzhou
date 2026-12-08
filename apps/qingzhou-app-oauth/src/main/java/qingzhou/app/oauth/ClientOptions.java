package qingzhou.app.oauth;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 客户端表单下拉的展示文案与协议标准值的双向映射。
 * 平台下拉选项的值同时是界面文案，因此选项使用简体中文；落库与协议处理仍使用标准值，
 * 避免展示文案进入令牌、授权码等协议语义。
 */
final class ClientOptions {
    static final String GRANT_AUTHORIZATION_CODE = "授权码模式";
    static final String GRANT_PASSWORD = "密码模式";
    static final String GRANT_CLIENT_CREDENTIALS = "客户端凭证";
    static final String GRANT_REFRESH_TOKEN = "刷新令牌";
    static final String GRANT_IMPLICIT = "隐式模式";

    static final String AUTH_BASIC = "HTTP Basic 客户端密钥";
    static final String AUTH_POST = "表单提交客户端密钥";
    static final String AUTH_NONE = "公开客户端（无密钥）";

    private static final Map<String, String> GRANT_CODES = new LinkedHashMap<>();
    private static final Map<String, String> AUTH_CODES = new LinkedHashMap<>();

    static {
        GRANT_CODES.put(GRANT_AUTHORIZATION_CODE, "authorization_code");
        GRANT_CODES.put(GRANT_PASSWORD, "password");
        GRANT_CODES.put(GRANT_CLIENT_CREDENTIALS, "client_credentials");
        GRANT_CODES.put(GRANT_REFRESH_TOKEN, "refresh_token");
        GRANT_CODES.put(GRANT_IMPLICIT, "implicit");

        AUTH_CODES.put(AUTH_BASIC, "client_secret_basic");
        AUTH_CODES.put(AUTH_POST, "client_secret_post");
        AUTH_CODES.put(AUTH_NONE, "none");
    }

    private ClientOptions() {
    }

    /**
     * 授予类型由多选下拉提交，平台以逗号拼接；标准值也按逗号拼接。
     */
    static String grantCodes(String labels) {
        return mapValues(labels, true);
    }

    static String grantLabels(String codes) {
        return mapValues(codes, false);
    }

    static String authMethodCode(String label) {
        if (Security.isEmpty(label)) return "";
        String value = label.trim();
        String code = AUTH_CODES.get(value);
        return code == null ? value : code;
    }

    static String authMethodLabel(String code) {
        if (Security.isEmpty(code)) return "";
        String value = code.trim();
        for (Map.Entry<String, String> entry : AUTH_CODES.entrySet()) {
            if (entry.getValue().equals(value)) return entry.getKey();
        }
        return value;
    }

    private static String mapValues(String values, boolean isLabelInput) {
        if (Security.isEmpty(values)) return "";
        StringBuilder mapped = new StringBuilder();
        for (String item : values.trim().split("\\s*,\\s*")) {
            if (item.isEmpty()) continue;
            if (mapped.length() > 0) mapped.append(',');
            mapped.append(isLabelInput ? lookup(GRANT_CODES, item) : reverseLookup(GRANT_CODES, item));
        }
        return mapped.toString();
    }

    private static String lookup(Map<String, String> mapping, String value) {
        String code = mapping.get(value);
        return code == null ? value : code;
    }

    private static String reverseLookup(Map<String, String> mapping, String value) {
        for (Map.Entry<String, String> entry : mapping.entrySet()) {
            if (entry.getValue().equals(value)) return entry.getKey();
        }
        return value;
    }
}
