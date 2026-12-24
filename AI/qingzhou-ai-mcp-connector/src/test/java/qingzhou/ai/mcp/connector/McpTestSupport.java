package qingzhou.ai.mcp.connector;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import qingzhou.http.client.HttpClient;
import qingzhou.http.client.HttpListener;
import qingzhou.http.client.Request;
import qingzhou.http.client.Response;
import qingzhou.json.Json;
import qingzhou.json.impl.JsonImpl;
import qingzhou.logger.Logger;

/**
 * 假 MCP 服务端：不起 HTTP 连接，按 Streamable HTTP 约定把 JSON-RPC 响应直接回调给 listener。
 * initialize 与 notifications/initialized 由夹具应答，业务方法交给 Responder。
 */
final class McpTestSupport {
    interface Responder {
        Map<String, Object> respond(String method, Map<String, Object> params) throws Exception;
    }

    /** 代理请求的 body 捕获口：仅测试夹具内部使用 */
    interface BodyCapture {
        byte[] capturedBody();
    }

    static Json json() {
        JsonImpl json = new JsonImpl();
        json.init(); // @Activate
        return json;
    }

    static Logger recordingLogger(List<String> warnings) {
        return (Logger) Proxy.newProxyInstance(McpTestSupport.class.getClassLoader(),
                new Class<?>[]{Logger.class}, (proxy, method, args) -> {
                    if ("warn".equals(method.getName()) && args != null && args.length > 0) {
                        warnings.add(String.valueOf(args[0]));
                        return null;
                    }
                    if (method.getName().startsWith("is") && method.getReturnType() == boolean.class) return false;
                    return objectDefault(proxy, method.getName(), args);
                });
    }

    static HttpClient fakeClient(Json json, Responder responder) {
        return (HttpClient) Proxy.newProxyInstance(McpTestSupport.class.getClassLoader(),
                new Class<?>[]{HttpClient.class}, (proxy, method, args) -> {
                    if ("buildRequest".equals(method.getName())) return newRequest();
                    if ("send".equals(method.getName())) {
                        return respond(json, responder, (Request) args[0],
                                args.length > 1 ? (HttpListener) args[1] : null);
                    }
                    return objectDefault(proxy, method.getName(), args);
                });
    }

    private static Request newRequest() {
        AtomicReference<byte[]> body = new AtomicReference<>();
        return (Request) Proxy.newProxyInstance(McpTestSupport.class.getClassLoader(),
                new Class<?>[]{Request.class, BodyCapture.class}, (proxy, method, args) -> {
                    if ("body".equals(method.getName())) {
                        body.set((byte[]) args[0]);
                        return proxy;
                    }
                    if ("capturedBody".equals(method.getName())) return body.get();
                    if (method.getReturnType() == Request.class) return proxy; // 流式设置一律返回自身
                    return objectDefault(proxy, method.getName(), args);
                });
    }

    @SuppressWarnings("unchecked")
    private static Response respond(Json json, Responder responder, Request request, HttpListener listener) throws Exception {
        Map<String, Object> envelope = json.fromJson(
                new String(((BodyCapture) request).capturedBody(), StandardCharsets.UTF_8), Map.class);
        String method = String.valueOf(envelope.get("method"));
        boolean initialize = "initialize".equals(method);

        Map<String, Object> result;
        if (initialize) {
            result = new HashMap<>();
            result.put("protocolVersion", "2025-06-18");
            result.put("capabilities", Collections.emptyMap());
        } else if (method.startsWith("notifications/")) {
            return response(202, null); // 通知无响应体
        } else {
            result = responder.respond(method, (Map<String, Object>) envelope.get("params"));
        }

        Map<String, Object> message = new LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("id", envelope.get("id"));
        message.put("result", result);
        if (listener != null) {
            listener.onBody("data: " + json.toJson(message));
            listener.onComplete();
        }
        return response(200, initialize ? "session-1" : null);
    }

    private static Response response(int status, String session) {
        return (Response) Proxy.newProxyInstance(McpTestSupport.class.getClassLoader(),
                new Class<?>[]{Response.class}, (proxy, method, args) -> {
                    if ("getStatus".equals(method.getName())) return status;
                    if ("getHeader".equals(method.getName())) {
                        return "Mcp-Session-Id".equals(args[0]) ? session : null;
                    }
                    if ("getBody".equals(method.getName())) return new byte[0];
                    return objectDefault(proxy, method.getName(), args);
                });
    }

    private static Object objectDefault(Object proxy, String name, Object[] args) {
        if ("hashCode".equals(name)) return System.identityHashCode(proxy);
        if ("equals".equals(name)) return args != null && args.length > 0 && proxy == args[0];
        if ("toString".equals(name)) return "stub";
        return null;
    }
}