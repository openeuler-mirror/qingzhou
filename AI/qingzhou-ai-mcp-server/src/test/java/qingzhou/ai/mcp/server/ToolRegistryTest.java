package qingzhou.ai.mcp.server;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.ai.ToolService;
import qingzhou.ai.impl.ToolParameterParserImpl;

/**
 * 工具注册表用例：tools/list 快照顺序须与注册顺序无关，客户端按清单 diff 判断工具变更
 */
public class ToolRegistryTest {

    @Test
    public void schemasAreSortedByNameRegardlessOfRegistrationOrder() {
        ToolRegistry registry = new ToolRegistry();
        registry.put(tool("zeta"));
        registry.put(tool("mid"));
        registry.put(tool("alpha"));
        Assert.assertEquals(schemaNames(registry), java.util.Arrays.asList("alpha", "mid", "zeta"));

        ToolRegistry reversed = new ToolRegistry();
        reversed.put(tool("alpha"));
        reversed.put(tool("mid"));
        reversed.put(tool("zeta"));
        Assert.assertEquals(schemaNames(reversed), schemaNames(registry));
    }

    @Test
    public void removeKeepsSnapshotSorted() {
        ToolRegistry registry = new ToolRegistry();
        ToolCache alpha = tool("alpha");
        registry.put(tool("zeta"));
        registry.put(alpha);
        registry.put(tool("mid"));
        registry.remove(alpha.toolService);
        Assert.assertEquals(schemaNames(registry), java.util.Arrays.asList("mid", "zeta"));
    }

    @Test
    public void duplicateNameFromDifferentServiceIsRejected() {
        ToolRegistry registry = new ToolRegistry();
        registry.put(tool("same"));
        try {
            registry.put(tool("same")); // 不同服务实例声明同名工具
            Assert.fail("expected duplicate tool name to be rejected");
        } catch (IllegalArgumentException e) {
            Assert.assertTrue(e.getMessage().contains("same"));
        }
        Assert.assertEquals(registry.schemas().size(), 1);
    }

    @Test
    public void rebindSameServiceRefreshesCache() {
        ToolRegistry registry = new ToolRegistry();
        ToolService service = newService();
        registry.put(new ToolCache(service, properties("t", "旧描述"), new ToolParameterParserImpl()));
        registry.put(new ToolCache(service, properties("t", "新描述"), new ToolParameterParserImpl()));
        Assert.assertEquals(registry.schemas().size(), 1);
        Assert.assertEquals(registry.schemas().get(0).get("description"), "新描述");
    }

    private static List<String> schemaNames(ToolRegistry registry) {
        List<String> names = new ArrayList<>();
        for (Map<String, Object> schema : registry.schemas()) names.add(String.valueOf(schema.get("name")));
        return names;
    }

    private static ToolCache tool(String name) {
        return new ToolCache(newService(), properties(name, "描述 " + name), new ToolParameterParserImpl());
    }

    // 非捕获 lambda 会被 JVM 缓存复用同一实例；注册表按服务实例判重，须用匿名类保证互不相同
    private static ToolService newService() {
        return new ToolService() {
            @Override
            public String invoke(Map<String, Object> args) {
                return "ok";
            }
        };
    }

    private static Map<String, Object> properties(String name, String description) {
        Map<String, Object> properties = new HashMap<>();
        properties.put(ToolService.TOOL_NAME, name);
        properties.put(ToolService.TOOL_DESCRIPTION, description);
        return properties;
    }
}