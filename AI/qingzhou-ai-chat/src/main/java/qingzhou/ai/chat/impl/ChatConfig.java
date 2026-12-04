package qingzhou.ai.chat.impl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Reference;
import qingzhou.ai.Constants;
import qingzhou.ai.SkillCatalog;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.json.Json;
import qingzhou.llm.Skill;
import qingzhou.logger.Logger;

@Component(configurationPid = "qingzhou-ai-chat", configurationPolicy = ConfigurationPolicy.REQUIRE,
        property = {HttpHandler.HANDLE_PATH + "=/ai/chat/config", HttpHandler.HANDLE_PATH_ABSOLUTE + "=true"})
public class ChatConfig implements HttpHandler {
    @Reference
    private Json json;
    @Reference
    private Logger logger;
    @Reference
    private SkillCatalog skillCatalog;

    private AttachmentLimits attachmentLimits;

    @Activate
    public void init(Map<String, String> config) {
        attachmentLimits = new AttachmentLimits(config);
    }

    @Override
    public void handle(HttpRequest httpRequest, HttpResponse httpResponse) throws Exception {
        Map<String, Object> data = new HashMap<>();

        Map<String, Object> attachments = new HashMap<>();
        attachments.put("maxFiles", attachmentLimits.maxFiles);
        attachments.put("maxFileSize", attachmentLimits.maxFileSizeMb);
        data.put("attachments", attachments);

        // 只取 name/description：tools() 对 MCP 会真的向服务器拉清单，列表接口不能触发
        List<Object> skills = new ArrayList<>();
        List<Object> mcp = new ArrayList<>();
        boolean catalogError = false;
        try {
            for (Map.Entry<Skill, Properties> entry : skillCatalog.skills().entrySet()) {
                Skill skill = entry.getKey();
                Map<String, Object> item = new HashMap<>();
                item.put("name", skill.name());
                item.put("description", skill.description());
                if (entry.getValue().containsKey(Constants.SKILL_MCP)) {
                    mcp.add(item);
                } else {
                    skills.add(item);
                }
            }
        } catch (Throwable t) {
            // 目录失败只降级：不能影响附件限额与聊天可用性
            logger.warn("failed to build skill list: " + t.getMessage());
            skills.clear();
            mcp.clear();
            catalogError = true;
        }
        data.put("skills", skills);
        data.put("mcp", mcp);
        data.put("catalogError", catalogError);

        httpResponse.contentTypeJsonUtf8().send(json.toJson(data));
    }
}
