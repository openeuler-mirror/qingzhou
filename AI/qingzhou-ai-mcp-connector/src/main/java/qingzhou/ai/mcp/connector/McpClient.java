package qingzhou.ai.mcp.connector;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicLong;

import qingzhou.http.client.*;
import qingzhou.json.Json;
import qingzhou.logger.Logger;

final class McpClient {
    private static final String FALLBACK_VERSION = "2025-03-26";
    private static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;
    private static final String SESSION_HEADER = "Mcp-Session-Id";
    private static final String PROTOCOL_HEADER = "MCP-Protocol-Version";
    private static final int ERROR_BODY_CHARS = 200;
    private static final int MAX_RESULT_CHARS = 20_000;
    private static final int MAX_TOOL_PAGES = 100; // 外部服务器行为不可信：分页不收敛时不得死循环

    private final McpConfig config;
    private final HttpClient httpClient;
    private final Json json;
    private final Logger logger;
    private final String qzVersion;
    private final int readTimeoutMs;

    private final AtomicLong requestIds = new AtomicLong();
    private volatile String protocolVersion; // 非 null 即已完成 initialize
    private volatile String sessionId;

    McpClient(McpConfig config, HttpClient httpClient, Json json, Logger logger, String qzVersion, int readTimeoutMs) {
        this.config = config;
        this.httpClient = httpClient;
        this.json = json;
        this.logger = logger;
        this.qzVersion = qzVersion;
        this.readTimeoutMs = readTimeoutMs;
    }

    List<Map<String, Object>> listTools() throws Exception {
        return withSession(() -> {
            List<Map<String, Object>> tools = new ArrayList<>();

            Set<String> seenCursors = new HashSet<>();
            String cursor = null;
            for (int page = 0; page < MAX_TOOL_PAGES; page++) {
                Map<String, Object> params = cursor == null ? null : Collections.singletonMap("cursor", cursor);
                Map<String, Object> result = request("tools/list", params);

                Object items = result.get("tools");
                if (items instanceof List) {
                    for (Object item : (List<?>) items) {
                        if (item instanceof Map) tools.add((Map<String, Object>) item);
                    }
                }
                String next = text(result.get("nextCursor"));
                if (next == null || next.isEmpty()) return tools;

                if (!seenCursors.add(next)) { // 重复 cursor 即不收敛，保留已收集部分并告警
                    logger.warn("mcp server [" + config.id + "] tools/list returned a repeated cursor, "
                            + "stopping pagination with " + tools.size() + " tools");
                    return tools;
                }
                cursor = next;
            }
            
            logger.warn("mcp server [" + config.id + "] tools/list exceeded " + MAX_TOOL_PAGES
                    + " pages, stopping pagination with " + tools.size() + " tools");
            return tools;
        });
    }

    String callTool(String toolName, Map<String, Object> arguments) throws Exception {
        return withSession(() -> {
            Map<String, Object> params = new HashMap<>();
            params.put("name", toolName);
            params.put("arguments", arguments == null ? Collections.emptyMap() : arguments);
            return extractContent(request("tools/call", params));
        });
    }

    private <T> T withSession(Callable<T> action) throws Exception {
        for (int attempt = 0; ; attempt++) {
            try {
                initialize();
                return action.call();
            } catch (Exception e) {
                if (attempt > 0 || !(e instanceof SessionLostException)) throw e;

                McpSkillMetrics.reconnect();
                logger.warn("mcp session of [" + config.id + "] expired, reconnecting");
                protocolVersion = null; // 强制重连后重新 initialize，服务端已丢失会话
                sessionId = null;
            }
        }
    }

    private synchronized void initialize() throws Exception {
        if (protocolVersion != null) return;

        Map<String, Object> clientInfo = new HashMap<>();
        clientInfo.put("name", "qingzhou");
        clientInfo.put("version", qzVersion);
        Map<String, Object> params = new HashMap<>();
        params.put("protocolVersion", "2025-06-18");
        params.put("capabilities", Collections.emptyMap());
        params.put("clientInfo", clientInfo);

        Map<String, Object> result = request("initialize", params);
        String negotiated = text(result.get("protocolVersion"));
        if (negotiated != null && negotiated.compareTo(FALLBACK_VERSION) < 0) { // 2025-03-26 之前为废弃的 HTTP+SSE 传输
            throw new IOException("mcp server [" + config.id + "] negotiated " + negotiated
                    + ", which predates the Streamable HTTP transport");
        }
        protocolVersion = negotiated == null ? FALLBACK_VERSION : negotiated;
        notifyInitialized();
    }

    private void notifyInitialized() {
        try {
            int status = send("notifications/initialized", null, null, null).getStatus();
            if (status < 200 || status >= 300) {
                logger.warn("mcp server [" + config.id + "] rejected notifications/initialized: status " + status);
            }
        } catch (Exception e) {
            logger.warn("failed to send notifications/initialized to [" + config.id + "]: " + e.getMessage());
        }
    }

    private static String extractContent(Map<String, Object> result) throws IOException {
        Object content = result.get("content");
        StringBuilder text = new StringBuilder();
        for (Object item : content instanceof List ? (List<?>) content : Collections.emptyList()) {
            if (!(item instanceof Map)) continue;
            Map<?, ?> part = (Map<?, ?>) item;
            if (text.length() > 0) text.append('\n');
            text.append("text".equals(part.get("type"))
                    ? Objects.toString(part.get("text"), "")
                    : "[" + part.get("type") + " content]");
        }

        String value = text.length() > MAX_RESULT_CHARS
                ? text.substring(0, MAX_RESULT_CHARS) + "\n…（内容过长已截断）" : text.toString();
        if (Boolean.TRUE.equals(result.get("isError")))
            throw new IOException(value.isEmpty() ? "mcp tool reported an error" : value);
        return value;
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private Map<String, Object> request(String method, Map<String, Object> params) throws Exception {
        McpSkillMetrics.request();
        long id = requestIds.incrementAndGet();
        // 等待上限略长于读超时：读超时先触发由 HttpListener 报错收口，此处只兜住彻底无响应的场景
        McpResponse mcpResponse = new McpResponse(json, config, id, readTimeoutMs + 5_000);
        Response response = send(method, params, id, mcpResponse);
        try {
            int status = response.getStatus();
            if (status < 200 || status >= 300) { // 非 2xx 不进入流式读取，无可取消的响应
                String body = new String(response.getBody(), StandardCharsets.UTF_8);
                String message = "mcp server [" + config.id + "] returned status " + status + ": "
                        + body.substring(0, Math.min(body.length(), ERROR_BODY_CHARS));
                throw status == 404 ? new SessionLostException(message) : new IOException(message); // 404 是 MCP 约定的会话失效
            }

            return mcpResponse.await();
        } catch (Exception e) {
            // 失败原因取值域固定：会话失效与其它传输失败对运维的含义完全不同
            McpSkillMetrics.failure(e instanceof SessionLostException ? "session_lost" : "transport");
            throw e;
        } finally {
            response.cancel();
        }
    }

    private Response send(String method, Map<String, Object> params, Long id, HttpListener listener) throws Exception {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("jsonrpc", "2.0");
        if (id != null) envelope.put("id", id);
        envelope.put("method", method);
        if (params != null) envelope.put("params", params);

        Request request = httpClient.buildRequest(config.url)
                .method(HttpMethod.POST)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .readTimeout(readTimeoutMs)
                .maxBodySize(MAX_RESPONSE_BYTES);
        // 仅对显式声明降级的服务器跳过校验（仍需 allow_ssl_trust_all=true）；合法证书的 HTTPS 端点不受闸门影响
        if (config.isTrustAllCertificates) request.trustAllCertificates();
        config.headers.forEach(request::header);
        if (protocolVersion != null) request.header(PROTOCOL_HEADER, protocolVersion);
        if (sessionId != null) request.header(SESSION_HEADER, sessionId);
        request.body(json.toJson(envelope).getBytes(StandardCharsets.UTF_8));

        Response response = httpClient.send(request, listener); // listener 为 null 即同步整读
        if ("initialize".equals(method)) { // 会话 id 仅由服务端在 initialize 响应下发，其余响应不得改写当前会话
            String session = response.getHeader(SESSION_HEADER);
            if (session != null) sessionId = session;
        }
        return response;
    }

    private static final class SessionLostException extends IOException {
        SessionLostException(String message) {
            super(message);
        }
    }
}
