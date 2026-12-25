package qingzhou.ai.mcp.connector;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import qingzhou.json.Json;

/**
 * 分页防御用例：外部服务器的 nextCursor 不可信，不收敛时必须停下并保留已收集部分
 */
public class McpClientTest {
    private final List<String> warnings = new ArrayList<>();
    private Json json;

    @BeforeMethod
    public void setUp() {
        warnings.clear();
        json = McpTestSupport.json();
    }

    @Test
    public void paginationConvergesAcrossPages() throws Exception {
        McpClient client = client((method, params) -> {
            Map<String, Object> result = new HashMap<>();
            if (params == null) { // 首页
                result.put("tools", Collections.singletonList(tool("a")));
                result.put("nextCursor", "c1");
            } else {
                Assert.assertEquals(params.get("cursor"), "c1");
                result.put("tools", Collections.singletonList(tool("b")));
            }
            return result;
        });
        List<Map<String, Object>> tools = client.listTools();
        Assert.assertEquals(tools.size(), 2);
        Assert.assertEquals(tools.get(0).get("name"), "a");
        Assert.assertEquals(tools.get(1).get("name"), "b");
        Assert.assertTrue(warnings.isEmpty());
    }

    @Test
    public void repeatedCursorStopsPagination() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        McpClient client = client((method, params) -> {
            calls.incrementAndGet();
            Map<String, Object> result = new HashMap<>();
            result.put("tools", Collections.singletonList(tool("a")));
            result.put("nextCursor", "same"); // 故障/恶意服务器：永远返回同一 cursor
            return result;
        });
        List<Map<String, Object>> tools = client.listTools();
        Assert.assertEquals(calls.get(), 2); // 第二次拿到重复 cursor 即停
        Assert.assertEquals(tools.size(), 2); // 已收集部分保留
        Assert.assertEquals(warnings.size(), 1);
        Assert.assertTrue(warnings.get(0).contains("repeated cursor"));
    }

    @Test
    public void pageCapStopsEndlessUniqueCursors() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        McpClient client = client((method, params) -> {
            Map<String, Object> result = new HashMap<>();
            result.put("tools", Collections.singletonList(tool("t" + calls.get())));
            result.put("nextCursor", "c" + calls.incrementAndGet()); // 每页新 cursor，永不收敛
            return result;
        });
        List<Map<String, Object>> tools = client.listTools();
        Assert.assertEquals(calls.get(), 100); // MAX_TOOL_PAGES 上限
        Assert.assertEquals(tools.size(), 100);
        Assert.assertEquals(warnings.size(), 1);
        Assert.assertTrue(warnings.get(0).contains("exceeded 100 pages"));
    }

    private McpClient client(McpTestSupport.Responder responder) {
        McpConfig config = new McpConfig("fake", "https://fake.example.com/mcp", null,
                Collections.emptyMap(), false);
        return new McpClient(config, McpTestSupport.fakeClient(json, responder), json,
                McpTestSupport.recordingLogger(warnings), "test", 5000);
    }

    static Map<String, Object> tool(String name) {
        Map<String, Object> tool = new HashMap<>();
        tool.put("name", name);
        return tool;
    }
}