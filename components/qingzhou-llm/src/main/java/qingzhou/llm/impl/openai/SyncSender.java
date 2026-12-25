package qingzhou.llm.impl.openai;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import qingzhou.crypto.Crypto;
import qingzhou.http.client.HttpClient;
import qingzhou.http.client.Request;
import qingzhou.http.client.Response;
import qingzhou.json.Json;
import qingzhou.llm.Attachment;
import qingzhou.llm.Skill;
import qingzhou.llm.Tool;
import qingzhou.llm.impl.LlmMetrics;
import qingzhou.llm.impl.ToolCallInfo;
import qingzhou.llm.impl.Utils;

class SyncSender {
    private final OpenAiChatModelBuilder builder;
    private final HttpClient httpClient;
    private final Json json;
    private final Crypto crypto;

    SyncSender(OpenAiChatModelBuilder builder, HttpClient httpClient, Json json, Crypto crypto) {
        this.builder = builder;
        this.httpClient = httpClient;
        this.json = json;
        this.crypto = crypto;
    }

    String chat(Map<String, Tool> baseTools, String message, Attachment... attachment) {
        try {
            Collection<Skill> activeSkills = Utils.getActiveSkills(builder.skills, message, builder.chatMemory, builder::newSameConfigBuilder);
            Map<String, Tool> activeTools = Utils.getActiveTools(activeSkills, baseTools);

            List<Object> messages = new ArrayList<>();
            messages.add(builder.buildSystemMessage(activeSkills));
            // 多轮对话历史：与流式路径保持一致
            builder.addChatMemory(messages);
            messages.add(builder.buildUserMessage(message, attachment));
            List<Object> toolDefs = builder.buildToolDefinitions(activeTools.values());

            for (int i = 0; i < builder.llmOptions.maxToolIterations; i++) {
                Response response = sendSync(messages, toolDefs, 0);
                Map<String, Object> msg = requireResponseMessage(response);

                List<ToolCallInfo> toolCalls = parseToolCalls((List<Map<String, Object>>) msg.get("tool_calls"));
                if (toolCalls.isEmpty()) {
                    String content = builder.extractText(msg.get("content"));
                    return content != null ? content : "";
                }
                LlmMetrics.toolIteration();
                messages.add(msg);
                for (ToolCallInfo toolCall : toolCalls) {
                    LlmMetrics.toolCall();
                    Utils.ToolOutcome toolOutcome = Utils.invokeTool(toolCall, activeTools, json, builder.interceptor);
                    messages.add(builder.buildToolMessage(toolCall.getId(), toolOutcome.content));
                }
            }
            Utils.println("Tool iterations have reached the limit: " + builder.llmOptions.maxToolIterations);
            messages.add(builder.buildUserMessageForMaxToolIterations());
            Response response = sendSync(messages, null, 0); // 工具调用到最大轮次后，也需要无工具再请求一次，强制要求给出最后结论
            Map<String, Object> msg = requireResponseMessage(response);
            String content = builder.extractText(msg.get("content"));
            return content != null ? content : "";
        } catch (Exception e) {
            // errorMessage 不带异常类型，补上类型便于定位失败原因
            Utils.println("Chat failed: " + e.getClass().getSimpleName() + ": " + Utils.errorMessage(e));
            return null;
        }
    }

    private Response sendSync(List<Object> messages, List<Object> toolDefs, int attempt) throws Exception {
        LlmMetrics.request(); // 同步路径（会话摘要）与流式共用调用量口径
        Response response;
        try {
            Request request = Utils.newLlmRequest(builder.buildLlmRequest(messages, toolDefs, false), false, builder, httpClient, json, crypto);
            response = httpClient.send(request);
        } catch (Exception e) {
            if (attempt < builder.llmOptions.maxRetries) {
                LlmMetrics.retry();
                Utils.sleepBackoff(attempt);
                return sendSync(messages, toolDefs, attempt + 1);
            }
            throw e;
        }
        int status = response.getStatus();
        if (status != 200) {
            // 同步响应体已读完并关闭流，连接可直接复用，无需 cancel（cancel 仅用于中止流式响应）
            if (Utils.isRetryableStatus(status) && attempt < builder.llmOptions.maxRetries) {
                LlmMetrics.retry();
                Utils.sleepBackoff(attempt);
                return sendSync(messages, toolDefs, attempt + 1);
            }
            LlmMetrics.failure(String.valueOf(status));
            throw new IllegalStateException("API error " + status + ": "
                    + Utils.truncate(new String(response.getBody(), StandardCharsets.UTF_8), 200, "error_body"));
        }
        return response;
    }

    private List<ToolCallInfo> parseToolCalls(List<Map<String, Object>> toolCalls) {
        List<ToolCallInfo> result = new ArrayList<>();
        if (toolCalls == null) return result;

        for (Map<String, Object> tc : toolCalls) {
            Map<String, Object> fn = (Map<String, Object>) tc.get("function");
            if (fn == null) continue;
            ToolCallInfo call = new ToolCallInfo();
            Object id = tc.get("id");
            call.setId(id != null ? String.valueOf(id) : "");
            Object name = fn.get("name");
            call.setName(name != null ? String.valueOf(name) : "");
            Object arguments = fn.get("arguments");
            call.setArguments(arguments != null ? String.valueOf(arguments) : null);
            result.add(call);
        }
        return result;
    }

    private Map<String, Object> requireResponseMessage(Response response) throws Exception {
        String body = new String(response.getBody(), StandardCharsets.UTF_8);
        Map<String, Object> data = json.fromJson(body, Map.class);
        List<Map<String, Object>> choices = (List<Map<String, Object>>) data.get("choices");
        if (choices == null || choices.isEmpty()) {
            // 200 但无 choices 属于异常响应（如网关返回了非 OpenAI 格式），并入失败路径而非冒充空回答
            throw new IllegalStateException("API returned no choices: " + Utils.truncate(body, 500, "error_body"));
        }
        Map<String, Object> message = (Map<String, Object>) choices.get(0).get("message");
        if (message == null) {
            throw new IllegalStateException("API response missing message: "
                    + Utils.truncate(body, 500, "error_body"));
        }
        return message;
    }
}
