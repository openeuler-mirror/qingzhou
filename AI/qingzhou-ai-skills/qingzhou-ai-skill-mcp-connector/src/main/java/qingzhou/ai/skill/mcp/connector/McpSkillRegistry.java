package qingzhou.ai.skill.mcp.connector;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Hashtable;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceRegistration;
import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.*;
import qingzhou.ai.Constants;
import qingzhou.ai.SkillService;
import qingzhou.common.Configs;
import qingzhou.crypto.Crypto;
import qingzhou.http.client.HttpClient;
import qingzhou.json.Json;
import qingzhou.logger.Logger;

/**
 * 按 mcp.json 动态注册技能：每个 MCP Server 注册为一个 SkillService。
 */
@Component(configurationPid = "qingzhou-ai-skill-mcp-connector", configurationPolicy = ConfigurationPolicy.REQUIRE,
        immediate = true, service = McpSkillRegistry.class) // 指标出口须按实现类引用技能清单
public class McpSkillRegistry {
    @Reference
    private HttpClient httpClient;
    @Reference
    private Json json;
    @Reference
    private Logger logger;
    @Reference
    private Crypto crypto;

    private final List<ServiceRegistration<?>> registrations = new ArrayList<>();
    // 与 registrations 同生命周期：指标只读取各技能已缓存的工具清单规模
    private final List<McpSkillService> skills = new ArrayList<>();

    @Activate
    public void init(ComponentContext context, Map<String, String> config) throws Exception {
        BundleContext bundleContext = context.getBundleContext();
        String qzVersion = config.get("qingzhou.version");
        int readTimeoutMs = Math.toIntExact(TimeUnit.SECONDS.toMillis(
                new Configs(config).between("read_timeout_seconds", 1, 600, 60)));
        Path mcpFile = Paths.get(config.get("qingzhou.instance"), "conf", "mcp.json");
        for (McpConfig server : McpConfig.load(mcpFile, json, crypto)) {
            McpClient client = new McpClient(server, httpClient, json, logger, qzVersion, readTimeoutMs);
            McpSkillService skill = new McpSkillService(server, client, logger);

            Hashtable<String, Object> properties = new Hashtable<>();
            properties.put(SkillService.SKILL_NAME, server.id);
            properties.put(SkillService.SKILL_DESCRIPTION, description(server));
            properties.put(Constants.SKILL_MCP, Boolean.TRUE);
            registrations.add(bundleContext.registerService(SkillService.class, skill, properties));
            skills.add(skill);
        }
    }

    int serverCount() {
        return registrations.size();
    }

    int cachedToolCount() {
        int cached = 0;
        for (McpSkillService skill : skills) {
            cached += skill.cachedToolCount();
        }
        return cached;
    }

    private static String description(McpConfig server) {
        String desc = server.description;
        return desc == null || desc.trim().isEmpty()
                ? "由 MCP 服务器 " + server.id + " 提供的工具集。" : desc;
    }

    @Deactivate
    public void destroy() {
        registrations.forEach(ServiceRegistration::unregister);
        skills.clear();
    }
}
