package qingzhou.ai.mcp.connector;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;

import qingzhou.ai.SkillService;
import qingzhou.ai.ToolService;
import qingzhou.json.Json;
import qingzhou.logger.Logger;

final class McpSkillService implements SkillService {
    private static final int MAX_NAME_LENGTH = 64; // OpenAI function name 约束
    private static final int NAME_HASH_CHARS = 8; // 截断防碰撞的短哈希长度（十六进制字符数）
    private static final int MAX_SCHEMA_CHARS = 2000; // 附加 schema 的限长，避免工具声明过长挤占上下文
    private static final Pattern ILLEGAL_CHAR = Pattern.compile("[^a-zA-Z0-9_-]");

    private final McpConfig config;
    private final McpClient client;
    private final Logger logger;
    private final Json json;
    private volatile Map<ToolService, Map<String, Object>> cached;

    McpSkillService(McpConfig config, McpClient client, Logger logger, Json json) {
        this.config = config;
        this.client = client;
        this.logger = logger;
        this.json = json;
    }

    @Override
    public Map<ToolService, Map<String, Object>> tools() {
        if (cached == null) {
            synchronized (this) {
                if (cached != null) return cached;

                Map<ToolService, Map<String, Object>> declared = new HashMap<>();
                try {
                    for (Map<String, Object> tool : client.listTools()) {
                        String name = Objects.toString(tool.get("name"), "");
                        if (!name.isEmpty())
                            declared.put(args -> client.callTool(name, args), properties(name, tool));
                    }
                } catch (Exception e) {
                    // 失败不写缓存：服务器恢复后下次调用可重试，避免永久空技能
                    McpSkillMetrics.failure("list_tools");
                    logger.warn("failed to load tools of mcp server [" + config.id + "]: " + e.getMessage());
                    return declared;
                }
                cached = declared;
            }
        }
        return cached;
    }

    // 指标入口：缓存为空表示清单尚未成功拉取，与「服务器无工具」必须区分
    int cachedToolCount() {
        Map<ToolService, Map<String, Object>> snapshot = cached;
        return snapshot == null ? 0 : snapshot.size();
    }

    // mcp__{server}__{tool} 三段式命名，避免不同 Server 的同名工具互相覆盖
    private Map<String, Object> properties(String toolName, Map<String, Object> tool) {
        String name = ILLEGAL_CHAR.matcher("mcp__" + config.id + "__" + toolName).replaceAll("_");
        String exposed = exposeName(name);

        Object schemaNode = tool.get("inputSchema");
        Map<?, ?> schema = schemaNode instanceof Map ? (Map<?, ?>) schemaNode : Collections.emptyMap();

        String description = Objects.toString(tool.get("description"), "");
        // 扁平参数只保留 type/description/required；嵌套对象、数组、枚举等被丢弃时附原始 schema 供模型读取完整契约
        if (losesStructure(schema)) {
            String schemaJson = schemaJson(schema);
            if (schemaJson != null) description = description + "\ninputSchema: " + schemaJson;
        }

        Map<String, Object> declared = new LinkedHashMap<>();
        declared.put(ToolService.TOOL_NAME, exposed);
        declared.put(ToolService.TOOL_DESCRIPTION, description.isEmpty() ? exposed : description);

        Object propertiesNode = schema.get("properties");
        if (!(propertiesNode instanceof Map)) return declared;

        Object requiredNode = schema.get("required");
        List<?> required = requiredNode instanceof List ? (List<?>) requiredNode : Collections.emptyList();
        int index = 0;
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) propertiesNode).entrySet()) {
            Map<?, ?> param = (Map<?, ?>) entry.getValue();
            String suffix = "." + ++index;
            declared.put(ToolService.PARAMETER_NAME + suffix, entry.getKey());
            declared.put(ToolService.PARAMETER_DESCRIPTION + suffix, Objects.toString(param.get("description"), ""));
            declared.put(ToolService.PARAMETER_REQUIRED + suffix, Boolean.toString(required.contains(entry.getKey())));
            declared.put(ToolService.PARAMETER_TYPE + suffix, Objects.toString(param.get("type"), ""));
        }
        return declared;
    }

    // 直接截断会让共享长前缀的工具同名，上游按重名跳过后工具静默消失；以全名短哈希收尾保证确定性唯一
    private static String exposeName(String name) {
        if (name.length() <= MAX_NAME_LENGTH) return name;

        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256").digest(name.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e); // JRE 规范保证可用，缺失即环境损坏
        }
        StringBuilder hash = new StringBuilder();
        for (int i = 0; i < NAME_HASH_CHARS / 2; i++) hash.append(String.format("%02x", digest[i]));
        return name.substring(0, MAX_NAME_LENGTH - NAME_HASH_CHARS - 1) + "_" + hash;
    }

    // 参数含 type/description 以外的键（properties/items/enum/anyOf 等）即判定扁平化有信息丢失
    private static boolean losesStructure(Map<?, ?> schema) {
        Object props = schema.get("properties");
        if (!(props instanceof Map)) return false;

        for (Object value : ((Map<?, ?>) props).values()) {
            if (!(value instanceof Map)) continue;

            for (Object key : ((Map<?, ?>) value).keySet()) {
                String k = String.valueOf(key);
                if (!"type".equals(k) && !"description".equals(k)) return true;
            }
        }
        return false;
    }

    private String schemaJson(Map<?, ?> schema) {
        try {
            String text = json.toJson(schema);
            return text.length() <= MAX_SCHEMA_CHARS ? text : text.substring(0, MAX_SCHEMA_CHARS) + "…（已截断）";
        } catch (Exception e) {
            logger.warn("failed to serialize inputSchema of mcp server [" + config.id + "]: " + e.getMessage());
            return null; // 附加信息失败不阻塞工具注册
        }
    }
}
