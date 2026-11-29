package qingzhou.ai.chat.impl;

import java.util.HashMap;
import java.util.Map;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Reference;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.json.Json;

@Component(configurationPid = "qingzhou-ai-chat", configurationPolicy = ConfigurationPolicy.REQUIRE,
        property = {HttpHandler.HANDLE_PATH + "=/ai/chat/config", HttpHandler.HANDLE_PATH_ABSOLUTE + "=true"})
public class ChatConfig implements HttpHandler {
    @Reference
    private Json json;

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

        String jsonData = json.toJson(data);
        httpResponse.contentTypeJsonUtf8()
                .send(jsonData);
    }
}
