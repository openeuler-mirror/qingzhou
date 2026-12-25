package qingzhou.llm.impl.openai;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import qingzhou.crypto.Crypto;
import qingzhou.http.client.HttpClient;
import qingzhou.http.client.HttpListener;
import qingzhou.http.client.Request;
import qingzhou.http.client.Response;
import qingzhou.json.Json;
import qingzhou.llm.*;
import qingzhou.llm.impl.LlmMetrics;
import qingzhou.llm.impl.ToolCallInfo;
import qingzhou.llm.impl.Utils;

class OpenAiChatModel implements ChatModel {
    // 输出被 max_tokens 等长度上限截断时，明确告知调用方
    private static final String TRUNCATED_NOTICE = "（输出已达长度上限，内容被截断）";

    private final OpenAiChatModelBuilder builder;
    private final HttpClient httpClient;
    private final Json json;
    private final Crypto crypto;
    private final Map<String, Tool> baseTools = new HashMap<>();
    private final SyncSender syncSender;

    OpenAiChatModel(OpenAiChatModelBuilder builder, HttpClient httpClient, Json json, Crypto crypto) {
        this.builder = builder;
        this.httpClient = httpClient;
        this.json = json;
        this.crypto = crypto;
        this.syncSender = new SyncSender(builder, httpClient, json, crypto);

        if (builder.tools != null) {
            builder.tools.forEach(tool -> baseTools.put(tool.name(), tool));
        }
    }

    @Override
    public String chat(String message, Attachment... attachment) {
        return syncSender.chat(baseTools, message, attachment);
    }

    @Override
    public void chat(String message, ChatListener chatListener, Attachment... attachment) {
        try {
            if (builder.skills != null && !builder.skills.isEmpty()) {
                // 技能匹配是同步的 LLM 调用且期间无其它事件，先告知客户端当前阶段，避免误判卡死
                chatListener.onSkillMatch();
            }
            Collection<Skill> activeSkills = Utils.getActiveSkills(builder.skills, message, builder.chatMemory, builder::newSameConfigBuilder);
            Map<String, Tool> activeTools = Utils.getActiveTools(activeSkills, baseTools);

            Map<String, Object> systemMessage = builder.buildSystemMessage(activeSkills);
            Map<String, Object> userMessage = builder.buildUserMessage(message, attachment);
            List<Object> toolDefinitions = builder.buildToolDefinitions(activeTools.values());

            List<Object> messages = new ArrayList<>();
            messages.add(systemMessage);
            builder.addChatMemory(messages); // 多轮对话历史：拼接在 system 与本次 user 消息之间，条数/长度由调用方截断
            messages.add(userMessage);
            // RUN_STARTED 已由 HTTP 层在受理请求时发出（见 AiChat），LLM 层不再负责会话生命周期
            doChat(messages, toolDefinitions, chatListener, activeTools, 0);
        } catch (Exception e) {
            chatListener.onError(Utils.errorMessage(e));
        }
    }

    /**
     * 一轮模型对话：新建流式监听器并发送请求（含 429/5xx/网络异常重试）。
     * 请求返回 200 后本方法立即返回，流式读取与后续回调（onBody/onComplete/onError）在后台线程进行。
     */
    private void doChat(List<Object> messages, List<Object> toolDefs, ChatListener chatListener, Map<String, Tool> tools, int toolIteration) {
        if (toolIteration >= builder.llmOptions.maxToolIterations) { // 达到工具调用上限：明确告知调用方，避免静默终止
            Utils.println("Tool iterations have reached the limit: " + toolIteration);
            messages.add(builder.buildUserMessageForMaxToolIterations());
            toolDefs = null; // 工具调用到最大轮次后，也需要无工具再请求一次，强制要求给出最后结论
        }
        LlmCallingListener llmCallingListener = new LlmCallingListener(messages, toolDefs, chatListener, tools, toolIteration);
        sendWithRetry(messages, toolDefs, chatListener, llmCallingListener, 0);
    }

    /**
     * 发送请求并对瞬时故障（HTTP 429/5xx、连接失败/超时等网络异常）做指数退避重试。
     * 200 时立即返回，流式读取交给 httpListener 在后台线程进行。
     */
    private void sendWithRetry(List<Object> messages, List<Object> toolDefs, ChatListener chatListener,
                               LlmCallingListener llmCallingListener, int attempt) {
        LlmMetrics.request(); // 每次实际发送计一次，重发由 retries_total 单列
        try {
            Request request = Utils.newLlmRequest(builder.buildLlmRequest(messages, toolDefs, true), true, builder, httpClient, json, crypto);
            Response response = httpClient.send(request, llmCallingListener);
            chatListener.onSubscribe(response::cancel);
            if (response.getStatus() == 200) return;

            if (Utils.isRetryableStatus(response.getStatus()) && attempt < builder.llmOptions.maxRetries) {
                LlmMetrics.retry();
                Utils.sleepBackoff(attempt);
                sendWithRetry(messages, toolDefs, chatListener, llmCallingListener, attempt + 1);
                return;
            }
            LlmMetrics.failure(String.valueOf(response.getStatus()));
            // 上游错误体可能含账号/路由等内部信息：只入服务端日志，客户端仅收通用文案
            Utils.println("llm api error " + response.getStatus() + ": "
                    + Utils.truncate(new String(response.getBody(), StandardCharsets.UTF_8), 200, "error_body"));
            chatListener.onError("模型服务返回错误（HTTP " + response.getStatus() + "）");
        } catch (Exception e) {
            // 网络异常（连接失败/超时等）同样属于瞬时故障，参与指数退避重试
            if (attempt < builder.llmOptions.maxRetries) {
                LlmMetrics.retry();
                Utils.sleepBackoff(attempt);
                sendWithRetry(messages, toolDefs, chatListener, llmCallingListener, attempt + 1);
                return;
            }
            LlmMetrics.failure("exception");
            chatListener.onError(Utils.errorMessage(e));
        }
    }

    private class LlmCallingListener implements HttpListener {
        private final List<Object> messages;
        private final List<Object> toolDefs;
        private final ChatListener chatListener;
        private final Map<String, Tool> tools;
        private final int toolIteration;

        private final StringBuilder content = new StringBuilder();
        private final StringBuilder reasoningContent = new StringBuilder();
        // 本轮服务端实际使用的思考字段名（reasoning / reasoning_content），按请求持有而非存于共享 builder
        private final AtomicReference<String> reasoningField = new AtomicReference<>();
        private final Map<Integer, ToolCallInfo> toolCalls = new TreeMap<>();
        private boolean streamRetried; // 流式读取中断后是否已重发过（仅允许一次，避免重复输出）
        private boolean parseFailureLogged; // 畸形 chunk 只记录首次，避免整条流刷屏
        private String finishReason; // 最后一个 chunk 的 finish_reason（stop / length / tool_calls ...）
        private Map<String, Object> usage; // 流式末尾 usage chunk（依赖 stream_options.include_usage）

        LlmCallingListener(List<Object> messages, List<Object> toolDefs, ChatListener chatListener, Map<String, Tool> tools, int toolIteration) {
            this.messages = messages;
            this.toolDefs = toolDefs;
            this.chatListener = chatListener;
            this.tools = tools;
            this.toolIteration = toolIteration;
        }

        @Override
        public void onBody(String line) {
            if (line == null || !line.startsWith("data:")) return;

            String data = line.substring(5).trim();
            if (data.isEmpty() || "[DONE]".equals(data)) return;

            try {
                Map<String, Object> chunk = json.fromJson(data, Map.class);

                // 流式末尾的 usage chunk：choices 为空、携带 usage（依赖 stream_options.include_usage）
                Map<String, Object> chunkUsage = (Map<String, Object>) chunk.get("usage");
                if (chunkUsage != null && !chunkUsage.isEmpty()) {
                    usage = chunkUsage;
                }

                List<Map<String, Object>> choices = (List<Map<String, Object>>) chunk.get("choices");
                if (choices == null || choices.isEmpty()) return;

                Map<String, Object> choice = choices.get(0);

                Object finishReasonObj = choice.get("finish_reason");
                if (finishReasonObj != null) {
                    finishReason = String.valueOf(finishReasonObj);
                }

                Map<String, Object> delta = (Map<String, Object>) choice.get("delta");
                if (delta == null) return;

                String reasoning = builder.extractReasoning(delta, reasoningField);
                if (!reasoning.isEmpty()) {
                    chatListener.onReasoning(reasoning);
                    reasoningContent.append(reasoning);
                }

                // 兼容 content 为字符串或数组（多模态 delta：[{type:text,text:...}]）的返回格式
                String text = builder.extractText(delta.get("content"));
                if (text != null && !text.isEmpty()) {
                    chatListener.onMessage(text);
                    content.append(text);
                }

                List<Map<String, Object>> deltaToolCalls = (List<Map<String, Object>>) delta.get("tool_calls");
                if (deltaToolCalls != null) {
                    for (Map<String, Object> dtc : deltaToolCalls) {
                        Object indexObj = dtc.get("index");
                        if (indexObj == null) continue; // 缺少 index 的增量无法正确归位，跳过
                        int index = ((Number) indexObj).intValue();
                        ToolCallInfo toolCallInfo = toolCalls.computeIfAbsent(index, k -> new ToolCallInfo());
                        if (dtc.get("id") != null) {
                            toolCallInfo.setId(String.valueOf(dtc.get("id")));
                        }
                        Map<String, Object> dfn = (Map<String, Object>) dtc.get("function");
                        if (dfn != null) {
                            // 空串须忽略：GLM 系流式会用收尾增量发 {id:null, name:"", arguments:"{}"}，覆盖会抹掉已到的工具名
                            if (dfn.get("name") != null && !String.valueOf(dfn.get("name")).isEmpty()) {
                                toolCallInfo.setName(String.valueOf(dfn.get("name")));
                            }
                            if (dfn.get("arguments") != null) {
                                String args = toolCallInfo.getArguments() != null ? toolCallInfo.getArguments() : "";
                                toolCallInfo.setArguments(args + dfn.get("arguments"));
                            }
                        }
                    }
                }
            } catch (Exception e) {
                // 单行解析失败不影响流式输出；仅首次记录，避免畸形流刷屏。计数不受日志抑制，否则畸形流被系统性低估
                LlmMetrics.streamParseFailure();
                if (!parseFailureLogged) {
                    parseFailureLogged = true;
                    Utils.println("failed to parse stream chunk: " + Utils.errorMessage(e));
                }
            }
        }

        @Override
        public void onComplete() {
            try {
                if (usage != null) {
                    int promptTokens = ((Number) usage.getOrDefault("prompt_tokens", 0)).intValue();
                    int completionTokens = ((Number) usage.getOrDefault("completion_tokens", 0)).intValue();
                    LlmMetrics.usage(promptTokens, completionTokens);
                    chatListener.onUsage(promptTokens, completionTokens,
                            ((Number) usage.getOrDefault("total_tokens", 0)).intValue());
                }

                if (!toolCalls.isEmpty()) {
                    // 前次的思考内容在后面轮次请求时也会提交，（deepseek 要求存在tool参数时，将前面的思维链内容带上）
                    messages.add(builder.buildAssistantMessage(content.toString(), reasoningContent.toString(), reasoningField.get(), toolCalls.values()));

                    chatListener.onReasoningPause();
                    LlmMetrics.toolIteration();
                    for (ToolCallInfo toolCallInfo : toolCalls.values()) {
                        LlmMetrics.toolCall();
                        chatListener.onToolCall(toolCallInfo.getId(), toolCallInfo.getName(), toolCallInfo.getArguments());
                        Utils.ToolOutcome outcome = Utils.invokeTool(toolCallInfo, tools, json, builder.interceptor);
                        messages.add(builder.buildToolMessage(toolCallInfo.getId(), outcome.content));
                        chatListener.onToolResult(toolCallInfo.getId(), toolCallInfo.getName(), outcome.ok);
                    }

                    doChat(messages, toolDefs, chatListener, tools, toolIteration + 1);
                } else {
                    if ("length".equals(finishReason)) {
                        // 输出被 max_tokens 截断：只在正文里提示一次，故须单独计数
                        LlmMetrics.truncation("output");
                        chatListener.onMessage(TRUNCATED_NOTICE);
                    }
                    chatListener.onComplete();
                }
            } catch (Exception e) {
                chatListener.onError(Utils.errorMessage(e));
            }
        }

        @Override
        public void onError(Throwable t) {
            LlmMetrics.streamInterruption(); // 无论是否重发都计入：这是上游流式稳定性的直接信号
            // 流式读取中断（如网络抖动）：若尚未输出任何内容（无正文、无工具调用），静默重发一次
            if (!streamRetried && content.length() == 0 && toolCalls.isEmpty()) {
                streamRetried = true;
                Utils.sleepBackoff(0);
                sendWithRetry(messages, toolDefs, chatListener, this, 0);
                return;
            }
            chatListener.onError(Utils.errorMessage(t));
        }
    }
}
