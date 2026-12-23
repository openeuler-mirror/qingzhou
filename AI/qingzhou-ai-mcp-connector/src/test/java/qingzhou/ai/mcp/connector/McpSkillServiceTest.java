package qingzhou.ai.mcp.connector;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import qingzhou.ai.ToolService;
import qingzhou.json.Json;

/**
 * 工具声明用例：长名截断不得碰撞丢工具；扁平化丢失的嵌套结构须以原始 schema 补齐
 */
public class McpSkillServiceTest {
    private final List<String> warnings = new ArrayList<>();
    private Json json;

    @BeforeMethod
    public void setUp() {
        warnings.clear();
        json = McpTestSupport.json();
    }

    @Test
    public void longNamesAreTruncatedWithoutCollision() throws Exception {
        String prefix = repeat("long_prefix_", 6); // 前缀本身已超 64 字符
        Map<String, Object> a = McpClientTest.tool(prefix + "alpha");
        Map<String, Object> b = McpClientTest.tool(prefix + "beta");
        Set<String> names = exposedNames(Arrays.asList(a, b));

        Assert.assertEquals(names.size(), 2); // 截断后仍唯一，不会被上游按重名跳过
        for (String name : names) {
            Assert.assertTrue(name.length() <= 64);
            Assert.assertTrue(name.startsWith("mcp__fake__"));
        }
        // 确定性：同一输入重复声明得到同一名称
        Assert.assertEquals(exposedNames(Arrays.asList(a, b)), names);
    }

    @Test
    public void shortNamesAreUntouched() throws Exception {
        Set<String> names = exposedNames(Collections.singletonList(McpClientTest.tool("query")));
        Assert.assertEquals(names, Collections.singleton("mcp__fake__query"));
    }

    @Test
    public void nestedSchemaIsAppendedToDescription() throws Exception {
        Map<String, Object> tool = McpClientTest.tool("create_issue");
        tool.put("description", "创建事项");
        Map<String, Object> nested = new HashMap<>();
        nested.put("type", "object");
        nested.put("properties", Collections.singletonMap("street",
                Collections.singletonMap("type", "string")));
        Map<String, Object> schema = new HashMap<>();
        schema.put("properties", Collections.singletonMap("address", nested));
        tool.put("inputSchema", schema);

        String description = firstDescription(tool);
        Assert.assertTrue(description.startsWith("创建事项"));
        Assert.assertTrue(description.contains("inputSchema:"));
        Assert.assertTrue(description.contains("street")); // 嵌套结构对模型可见
    }

    @Test
    public void flatSchemaIsNotAppended() throws Exception {
        Map<String, Object> tool = McpClientTest.tool("ping");
        tool.put("description", "探活");
        Map<String, Object> param = new HashMap<>();
        param.put("type", "string");
        param.put("description", "目标");
        Map<String, Object> schema = new HashMap<>();
        schema.put("properties", Collections.singletonMap("host", param));
        tool.put("inputSchema", schema);

        Assert.assertEquals(firstDescription(tool), "探活"); // 无信息丢失时不附加噪声
    }

    @Test
    public void appendedSchemaIsCapped() throws Exception {
        Map<String, Object> tool = McpClientTest.tool("big");
        tool.put("description", "大 schema");
        Map<String, Object> param = new HashMap<>();
        param.put("type", "string");
        param.put("enum", Collections.singletonList(repeat("x", 5000))); // 触发附加且超长
        Map<String, Object> schema = new HashMap<>();
        schema.put("properties", Collections.singletonMap("p", param));
        tool.put("inputSchema", schema);

        String description = firstDescription(tool);
        Assert.assertTrue(description.contains("inputSchema:"));
        Assert.assertTrue(description.length() < 2200); // 2000 上限 + 前缀与截断标记
        Assert.assertTrue(description.contains("已截断"));
    }

    private Set<String> exposedNames(List<Map<String, Object>> tools) throws Exception {
        Set<String> names = new HashSet<>();
        for (Map<String, Object> properties : declarations(tools)) {
            names.add(String.valueOf(properties.get(ToolService.TOOL_NAME)));
        }
        return names;
    }

    private String firstDescription(Map<String, Object> tool) throws Exception {
        return String.valueOf(declarations(Collections.singletonList(tool)).get(0)
                .get(ToolService.TOOL_DESCRIPTION));
    }

    private List<Map<String, Object>> declarations(List<Map<String, Object>> tools) throws Exception {
        McpConfig config = new McpConfig("fake", "https://fake.example.com/mcp", null,
                Collections.emptyMap(), false);
        McpClient client = new McpClient(config, McpTestSupport.fakeClient(json, (method, params) -> {
            Map<String, Object> result = new HashMap<>();
            result.put("tools", tools);
            return result;
        }), json, McpTestSupport.recordingLogger(warnings), "test", 5000);
        McpSkillService service = new McpSkillService(config, client,
                McpTestSupport.recordingLogger(warnings), json);
        return new ArrayList<>(service.tools().values());
    }

    private static String repeat(String text, int times) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < times; i++) builder.append(text);
        return builder.toString();
    }
}