package qingzhou.ai.mcp.server;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import qingzhou.ai.ToolService;

// 插件工具注册表：随 OSGi 服务增删维护 tools/list 快照
class ToolRegistry {
    private final Map<String, ToolCache> tools = new ConcurrentHashMap<>();
    private volatile List<Map<String, Object>> toolSchemas = Collections.emptyList();

    // 增删与快照重建同锁：两者交错会让 toolSchemas 与 tools 不一致
    synchronized void put(ToolCache toolCache) {
        ToolCache previous = tools.putIfAbsent(toolCache.toolName, toolCache);
        if (previous != null) {
            if (previous.toolService != toolCache.toolService) {
                throw new IllegalArgumentException("duplicate MCP tool name: " + toolCache.toolName);
            }
            tools.put(toolCache.toolName, toolCache); // 同一服务重新绑定：刷新缓存
        }
        rebuild();
    }

    synchronized void remove(ToolService tool) {
        tools.values().removeIf(toolCache -> toolCache.toolService == tool);
        rebuild();
    }

    ToolCache find(String toolName) {
        return tools.get(toolName);
    }

    List<Map<String, Object>> schemas() {
        return toolSchemas;
    }

    int size() {
        return tools.size();
    }

    private void rebuild() {
        // 按工具名排序：ConcurrentHashMap 遍历顺序随哈希桶/注册顺序变化，客户端按清单 diff 判断工具变更，顺序须可复现
        List<ToolCache> sorted = new ArrayList<>(tools.values());
        sorted.sort(Comparator.comparing(t -> t.toolName));
        List<Map<String, Object>> schemas = new ArrayList<>(sorted.size());
        for (ToolCache toolCache : sorted) {
            schemas.add(toolCache.toolSchema);
        }
        toolSchemas = Collections.unmodifiableList(schemas);
    }
}
