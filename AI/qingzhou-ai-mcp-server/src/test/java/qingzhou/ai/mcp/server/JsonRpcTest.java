package qingzhou.ai.mcp.server;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import qingzhou.ai.ToolCallInterceptionService;
import qingzhou.http.server.HttpRequest;
import qingzhou.json.impl.JsonImpl;
import qingzhou.logger.Logger;

/**
 * JSON-RPC 传输层用例：批大小防御与既有批处理语义回归
 */
public class JsonRpcTest {
    private JsonRpc rpc;

    @BeforeMethod
    public void setUp() {
        JsonImpl json = new JsonImpl();
        json.init(); // @Activate
        McpMethods methods = new McpMethods(new ToolRegistry(),
                stub(ToolCallInterceptionService.class), stub(Logger.class), new ToolCallStats(), "test");
        rpc = new JsonRpc(json, stub(Logger.class), methods);
    }

    @Test
    public void oversizedBatchIsRejectedAsAWhole() {
        StringBuilder batch = new StringBuilder("[");
        for (int i = 0; i < 101; i++) {
            if (i > 0) batch.append(',');
            batch.append(ping(i));
        }
        batch.append(']');

        JsonRpc.Reply reply = dispatch(batch.toString());
        Assert.assertEquals(reply.status, 400);
        Assert.assertTrue(errorMessage(reply).contains("Batch too large"));
    }

    @Test
    public void batchWithinCapIsProcessed() {
        JsonRpc.Reply reply = dispatch("[" + ping(1) + "," + ping(2) + "]");
        Assert.assertEquals(reply.status, 200);
        Assert.assertEquals(((List<?>) reply.body).size(), 2);
    }

    @Test
    public void notificationOnlyBatchReturnsNoContent() {
        String notification = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}";
        JsonRpc.Reply reply = dispatch("[" + notification + "," + notification + "]");
        Assert.assertEquals(reply.status, 202);
        Assert.assertNull(reply.body);
    }

    @Test
    public void emptyBatchIsRejected() {
        Assert.assertEquals(dispatch("[]").status, 400);
    }

    @Test
    public void malformedJsonIsParseError() {
        JsonRpc.Reply reply = dispatch("{broken");
        Assert.assertEquals(reply.status, 400);
        Assert.assertTrue(errorMessage(reply).contains("Parse error"));
    }

    @Test
    public void initializeInBatchIsRejectedPerEntry() {
        String initialize = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}";
        JsonRpc.Reply reply = dispatch("[" + initialize + "," + ping(2) + "]");
        Assert.assertEquals(reply.status, 200);
        List<?> replies = (List<?>) reply.body;
        Assert.assertTrue(String.valueOf(replies.get(0)).contains("must not be batched"));
        Assert.assertTrue(String.valueOf(replies.get(1)).contains("result"));
    }

    @Test
    public void unknownMethodIsMethodNotFound() {
        JsonRpc.Reply reply = dispatch("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"no/such\"}");
        Assert.assertEquals(reply.status, 200);
        Assert.assertTrue(errorMessage(reply).contains("Method not found"));
    }

    private JsonRpc.Reply dispatch(String body) {
        return rpc.dispatch(stub(HttpRequest.class), body.getBytes(StandardCharsets.UTF_8));
    }

    @SuppressWarnings("unchecked")
    private static String errorMessage(JsonRpc.Reply reply) {
        Object error = ((Map<String, Object>) reply.body).get("error");
        return String.valueOf(((Map<String, Object>) error).get("message"));
    }

    private static String ping(int id) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"ping\"}";
    }

    private static <T> T stub(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(JsonRpcTest.class.getClassLoader(),
                new Class<?>[]{type}, (proxy, method, args) -> {
                    if (method.getName().startsWith("is") && method.getReturnType() == boolean.class) return false;
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("equals".equals(method.getName())) return args != null && args.length > 0 && proxy == args[0];
                    if ("toString".equals(method.getName())) return "stub";
                    return null;
                }));
    }
}