package qingzhou.ai.chat.impl;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import org.osgi.service.component.annotations.*;
import qingzhou.common.Configs;
import qingzhou.http.server.*;
import qingzhou.json.Json;
import qingzhou.llm.ChatModel;
import qingzhou.llm.ChatModelFactory;
import qingzhou.logger.Logger;

/**
 * AI 分析摘要：页面把已经统计好的数据交过来，由模型写一段简短的结论和建议，流式返回。
 * AI台账、AI巡检、AI扫漏、AI调优共用这一个接口，按场景区分写法（见 {@link AnalysisScenes}）。
 * 不使用技能、工具和会话记忆，结果不保存。
 */
@Component(configurationPid = "qingzhou-ai-chat", configurationPolicy = ConfigurationPolicy.REQUIRE,
        property = {
                HttpHandler.HANDLE_PATH + "=/ai/analysis/stream",
                HttpHandler.HANDLE_PATH_ABSOLUTE + "=true",
                HttpHandler.HANDLE_METHODS + "=POST"})
public class AiAnalysis implements HttpHandler {
    // 摘要只有几句话，限制输出长度避免模型跑题后持续输出
    private static final int MAX_OUTPUT_TOKENS = 1000;

    @Reference
    private Logger logger;
    @Reference
    private Json json;
    @Reference
    private ChatModelFactory chatModelFactory;

    private StreamTimeouts streamTimeouts;
    // 交给模型的数据的字符上限：防止借分析接口放大 prompt
    private int maxDataChars;

    @Activate
    public void init(Map<String, String> config) {
        streamTimeouts = new StreamTimeouts(config);
        maxDataChars = Math.toIntExact(new Configs(config).between("analysis_max_data_chars", 1000, 200_000, 20_000));
    }

    @Override
    public void handle(HttpRequest httpRequest, HttpResponse httpResponse) throws Exception {
        Map<String, String> request = parseRequest(httpRequest);
        if (request == null) {
            httpResponse.status(400);
            return;
        }

        // 模型回调在后台线程写响应，须在返回前声明异步，框架不再自动收尾
        httpResponse.async();
        httpResponse.contentType("text/event-stream; charset=utf-8")
                .header("connection", "keep-alive")
                .header("cache-control", "no-cache")
                .header("x-accel-buffering", "no");

        SseChatListener sseListener = new SseChatListener(httpResponse, logger, json, streamTimeouts);
        try {
            ChatModel chatModel = chatModelFactory.newChatModelBuilder()
                    .systemPrompt(request.get("systemPrompt"))
                    .enableThinking(false)
                    .maxTokens(MAX_OUTPUT_TOKENS)
                    .build();

            // 摘要不进会话：没有会话标识，也不保存结果
            sseListener.setStarted("", "", new SseChatListener.MessageAggregator() {
                @Override
                void aggregatedMessage(String content) {
                }
            });
            chatModel.chat(request.get("question"), sseListener);
        } catch (Throwable t) {
            // 模型未配置等前置异常必须以事件告知客户端，否则连接被静默断开
            String msg = t.getMessage() != null && !t.getMessage().isEmpty() ? t.getMessage() : t.toString();
            logger.error("ai analysis request failed: " + msg, t);
            sseListener.onError(msg);
        }
    }

    // 解析并校验请求参数；非法时返回 null（调用方按 400 处理）
    private Map<String, String> parseRequest(HttpRequest httpRequest) {
        byte[] body = httpRequest.getBody();
        if (body == null || body.length == 0) return null;

        Map<String, Object> params;
        try {
            params = json.fromJson(new String(body, StandardCharsets.UTF_8), HashMap.class);
        } catch (Exception e) {
            // 不输出请求体原文：其中是待分析的业务数据
            logger.error("failed to convert analysis request body to JSON, body length=" + body.length, e);
            return null;
        }
        if (params == null) return null;

        Object sceneValue = params.get("scene");
        Object data = params.get("data");
        if (!(sceneValue instanceof String) || data == null) return null;

        String scene = (String) sceneValue;
        Object langValue = params.get("lang");
        String lang = langValue instanceof String ? (String) langValue : "";
        if (scene.length() > AnalysisScenes.MAX_SCENE_CHARS || lang.length() > AnalysisScenes.MAX_LANG_CHARS) {
            return null;
        }

        String systemPrompt = AnalysisScenes.systemPrompt(scene, lang);
        if (systemPrompt == null) return null;

        String dataJson;
        try {
            dataJson = json.toJson(data);
        } catch (Exception e) {
            logger.error("failed to serialize analysis data", e);
            return null;
        }
        if (dataJson.length() > maxDataChars) return null;

        // 数据放在明确的起止标记之间：应用名称、实例地址等来自页面，只能当作资料
        String question = "请根据下面的数据写分析摘要：\n<data>\n" + dataJson + "\n</data>";

        Map<String, String> request = new HashMap<>();
        request.put("systemPrompt", systemPrompt);
        request.put("question", question);
        return request;
    }
}
