package qingzhou.ai.mcp.connector;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import qingzhou.crypto.Crypto;
import qingzhou.json.Json;
import qingzhou.logger.Logger;

final class McpConfig {
    private static final String AUTH_HEADER = "Authorization";
    private static final String BEARER_PREFIX = "Bearer ";

    final String id;
    final String url;
    final String description;
    final Map<String, String> headers;
    final boolean isTrustAllCertificates;

    McpConfig(String id, String url, String description, Map<String, String> headers, boolean isTrustAllCertificates) {
        this.id = id;
        this.url = url;
        this.description = description;
        this.headers = headers;
        this.isTrustAllCertificates = isTrustAllCertificates;
    }

    @SuppressWarnings("unchecked")
    static List<McpConfig> load(Path file, Json json, Crypto crypto, Logger logger) throws Exception {
        Map<String, Object> root = json.fromJson(new String(Files.readAllBytes(file), StandardCharsets.UTF_8), Map.class);
        Map<String, Object> servers = (Map<String, Object>) root.get("mcpServers");
        if (servers == null) return Collections.emptyList();

        List<McpConfig> configs = new ArrayList<>(servers.size());
        servers.forEach((id, value) -> {
            Map<String, Object> entry = (Map<String, Object>) value;
            Object enabled = entry.get("enabled"); // 未配置时默认启用
            if (enabled != null && !Boolean.parseBoolean(String.valueOf(enabled))) return;

            // 兼容 Claude 等外部配置的显式 type 标注：本平台仅支持 Streamable HTTP，
            // sse/stdio 等不认识的类型在加载期明确跳过，而不是静默忽略后到运行期才含糊失败
            String type = trimToNull(entry.get("type"));
            if (type != null && !isHttpType(type)) {
                logger.warn("skip mcp server [" + id + "]: unsupported type [" + type
                        + "], only Streamable HTTP is supported");
                return;
            }

            String url = trimToNull(entry.get("url"));
            if (url == null) {
                // stdio 条目（command/args/env）无法在本平台拉起本地进程，指路网关代理方案
                if (entry.get("command") != null) {
                    logger.warn("skip mcp server [" + id + "]: stdio transport (command/args/env) is not supported; "
                            + "expose a Streamable HTTP endpoint or use a gateway proxy (e.g. mcp-remote/supergateway)");
                } else {
                    logger.warn("skip mcp server [" + id + "]: missing url");
                }
                return;
            }
            if (!isHttpUrl(url)) {
                logger.warn("skip mcp server [" + id + "]: invalid url [" + url
                        + "], expect an absolute http(s) endpoint");
                return;
            }

            Map<String, String> headers = new LinkedHashMap<>();
            Map<String, Object> raw = (Map<String, Object>) entry.getOrDefault("headers", Collections.emptyMap());
            raw.forEach((name, text) -> {
                String headerValue = String.valueOf(text);

                // HTTP header 名/scheme 大小写不敏感；仅 Bearer 凭证是加密项，其余 header 原样透传以免明文被误判为损坏密文
                if (AUTH_HEADER.equalsIgnoreCase(name)
                        && headerValue.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
                    headerValue = headerValue.substring(0, BEARER_PREFIX.length()) +
                            crypto.getGlobalCipher().tryDecrypt(
                                    headerValue.substring(BEARER_PREFIX.length()),
                                    "mcpServers." + id + ".headers." + name);
                }

                headers.put(name, headerValue);
            });
            // 跳过校验须按服务器显式声明，默认 false；误拼写只会导致握手失败，不会静默放行
            boolean isTrustAllCertificates = Boolean.parseBoolean(String.valueOf(entry.get("trustAllCertificates")));
            configs.add(new McpConfig(id, url, (String) entry.get("description"), headers, isTrustAllCertificates));
        });
        return configs;
    }

    private static String trimToNull(Object value) {
        if (value == null) return null;
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static boolean isHttpType(String type) {
        return "http".equalsIgnoreCase(type)
                || "streamable-http".equalsIgnoreCase(type)
                || "streamable_http".equalsIgnoreCase(type);
    }

    private static boolean isHttpUrl(String url) {
        try {
            URI uri = URI.create(url);
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
