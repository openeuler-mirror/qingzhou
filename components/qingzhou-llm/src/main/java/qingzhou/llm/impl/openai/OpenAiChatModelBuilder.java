package qingzhou.llm.impl.openai;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import qingzhou.crypto.Crypto;
import qingzhou.http.client.HttpClient;
import qingzhou.json.Json;
import qingzhou.llm.*;
import qingzhou.llm.impl.ChatModelBuilderBase;
import qingzhou.llm.impl.ImageAttachment;
import qingzhou.llm.impl.ToolCallInfo;
import qingzhou.llm.impl.Utils;
import qingzhou.llm.openai.ImageDetail;
import qingzhou.llm.openai.OpenAiDialect;
import qingzhou.llm.openai.ReasoningEffort;
import qingzhou.llm.openai.ResponseFormat;

public class OpenAiChatModelBuilder extends ChatModelBuilderBase implements OpenAiDialect {
    private final HttpClient httpClient;
    private final Json json;
    private final Crypto crypto;

    // 这些都是单次 build 前的配置项：改为私有，防止 build 后被外部直接改写造成配置串味；
    // 每次 newChatModelBuilder() 返回全新实例，本就是按请求隔离，不存在跨对话共享
    private ReasoningEffort effort;
    private ImageDetail imageDetail;
    private ResponseFormat format;

    public OpenAiChatModelBuilder(String baseUrl, String apiKey, String model, HttpClient httpClient, Json json, Crypto crypto) {
        super(baseUrl, apiKey, model);

        this.httpClient = httpClient;
        this.json = json;
        this.crypto = crypto;
    }

    /**
     * 同配置新 builder：技能匹配须用无技能的独立实例，避免共享技能配置导致匹配递归
     */
    OpenAiChatModelBuilder newSameConfigBuilder() {
        OpenAiChatModelBuilder builder = new OpenAiChatModelBuilder(baseUrl, apiKey, model, httpClient, json, crypto);
        // 复用参数清单写入新实例自身的 options：派生实例与源各自独立，互不影响
        llmOptions.applyTo(builder);
        return builder;
    }

    @Override
    protected ChatModel buildInternal() {
        return new OpenAiChatModel(this, httpClient, json, crypto);
    }

    @Override
    public ChatModelFactory.ChatModelBuilder enableThinking(boolean enableThinking) {
        checkSealed();
        if (enableThinking) {
            if (this.effort == null || this.effort == ReasoningEffort.none) {
                this.effort = ReasoningEffort.medium;
            }
        } else {
            this.effort = ReasoningEffort.none;
        }
        return this;
    }

    @Override
    public LlmDialect getLlmDialect() {
        checkSealed();
        return this;
    }

    @Override
    public OpenAiDialect reasoningEffort(ReasoningEffort effort) {
        checkSealed();
        this.effort = effort;
        return this;
    }

    @Override
    public OpenAiDialect imageDetail(ImageDetail imageDetail) {
        checkSealed();
        this.imageDetail = imageDetail;
        return this;
    }

    @Override
    public OpenAiDialect responseFormat(ResponseFormat format) {
        checkSealed();
        this.format = format;
        return this;
    }

    void addChatMemory(List<Object> messages) {
        ChatMemory chatMemory = this.chatMemory;
        if (chatMemory == null) return;
        List<ChatMemory.Message> messageList = chatMemory.getMessageList();
        if (messageList == null) return;

        messageList.forEach(msg -> {
            String role;
            String content = msg.content();
            if (msg instanceof ChatMemory.SummaryMessage) {
                // 摘要自成一条背景消息，排在历史之前，不与系统提示词缝合
                role = "system";
                content = "[此前对话摘要]\n" + content;
            } else if (msg instanceof ChatMemory.UserMessage) {
                role = "user";
            } else if (msg instanceof ChatMemory.AssistantMessage) {
                role = "assistant";
            } else {
                return;
            }

            Map<String, Object> historyMessage = new HashMap<>();
            historyMessage.put("role", role);
            historyMessage.put("content", content);
            messages.add(historyMessage);
        });
    }

    Map<String, Object> buildLlmRequest(List<Object> messages, List<Object> toolDefs, boolean stream) {
        Map<String, Object> req = new HashMap<>();
        req.put("model", model);
        req.put("messages", messages);
        req.put("stream", stream);
        if (effort != null) {
            req.put("reasoning_effort", effort.name());
        }
        if (llmOptions.maxTokens > 0) {
            req.put("max_tokens", llmOptions.maxTokens);
        }
        if (format != null) {
            Map<String, String> responseFormat = new HashMap<>();
            responseFormat.put("type", format.name());
            req.put("response_format", responseFormat);
        }
        if (stream) {
            // 请求流式响应末尾附带 usage 统计（最后一个 chunk 的 choices 为空、携带 usage 字段）
            Map<String, Object> streamOptions = new HashMap<>();
            streamOptions.put("include_usage", true);
            req.put("stream_options", streamOptions);
        }
        if (toolDefs != null && !toolDefs.isEmpty()) {
            req.put("tools", toolDefs);
        }
        return req;
    }

    List<Object> buildToolDefinitions(Collection<Tool> tools) {
        // 按工具名排序：工具定义会渲染进提示词前缀，确定序可最大化前缀缓存（vLLM APC / DeepSeek / OpenAI 自动缓存）命中，跨技能切换与重启也稳定
        return tools.stream().sorted(Comparator.comparing(Tool::name)).map(tool -> {
            Map<String, Object> parameters = new HashMap<>();
            parameters.put("type", "object");
            Map<String, Object> paramMap = new HashMap<>();
            Parameter[] params = tool.parameters();
            if (params != null) {
                List<String> required = new ArrayList<>();
                for (Parameter param : params) {
                    Map<String, Object> prop = new HashMap<>();
                    String type = param.type();
                    if (type == null || type.isEmpty()) {
                        type = "string"; // 缺省类型：JSON Schema 的 type 不接受 null
                    }
                    prop.put("type", type);
                    if (param.description() != null) {
                        prop.put("description", param.description());
                    }
                    paramMap.put(param.name(), prop);
                    if (param.required()) {
                        required.add(param.name());
                    }
                }
                if (!required.isEmpty()) {
                    parameters.put("required", required);
                }
            }
            parameters.put("properties", paramMap);

            Map<String, Object> function = new HashMap<>();
            function.put("name", tool.name());
            if (tool.description() != null) {
                function.put("description", tool.description());
            }
            function.put("parameters", parameters);

            Map<String, Object> toolDef = new HashMap<>();
            toolDef.put("type", "function");
            toolDef.put("function", function);
            return toolDef;
        }).collect(Collectors.toList());
    }

    /**
     * 思考内容的字段名没有统一标准：OpenAI 的 Chat Completions 规范里根本没有该字段，
     * 各家都是自行扩展，且还在演进——vLLM 已把 reasoning_content 改名为 reasoning
     * DeepSeek 及旧版本仍是 reasoning_content。因此这里两个都认。
     * <p>
     * 字段名经 fieldRef 交由调用方按请求持有：builder 会被并发对话共享，
     * 存实例字段会跨请求互相覆盖，导致思考内容以错误的字段名回传。
     */
    String extractReasoning(Map<String, Object> delta, AtomicReference<String> fieldRef) {
        Object value = delta.get("reasoning");
        if (value != null) {
            fieldRef.set("reasoning");
        } else {
            value = delta.get("reasoning_content");
            if (value != null) {
                fieldRef.set("reasoning_content");
            }
        }

        return value != null ? value.toString() : "";
    }

    /**
     * 将流式累积的 ToolCall 转为标准 OpenAI assistant 消息的 tool_calls 结构：
     * [{"id":"...","type":"function","function":{"name":"...","arguments":"..."}}]
     * <p>
     * 注意：不能直接把 ToolCall 对象交给 JSON 序列化——OpenAI 要求
     * {"id","type","function":{"name","arguments"}} 的嵌套包装结构，需手工组装。
     * <p>
     * reasoningField 本轮服务端实际使用的思考字段名（reasoning / reasoning_content）。
     * 思考内容需按原字段名回传，否则部分服务端（如 deepseek）会校验失败。
     */
    Map<String, Object> buildAssistantMessage(String content, String reasoning, String reasoningField, Collection<ToolCallInfo> toolCalls) {
        List<Map<String, Object>> calls = new ArrayList<>();
        if (toolCalls != null) {
            for (ToolCallInfo tc : toolCalls) {
                Map<String, Object> call = new HashMap<>();
                call.put("id", tc.getId());
                call.put("type", "function");
                Map<String, Object> fn = new HashMap<>();
                fn.put("name", tc.getName());
                fn.put("arguments", tc.getArguments() != null && !tc.getArguments().isEmpty() ? tc.getArguments() : "{}");
                call.put("function", fn);
                calls.add(call);
            }
        }

        Map<String, Object> msg = new HashMap<>();
        msg.put("role", "assistant");
        msg.put("content", content);

        if (reasoningField != null && reasoning != null && !reasoning.isEmpty()) {
            // 用服务端本轮实际返回的字段名回传；未收到思考内容时沿用 reasoning_content（空串），保持向后兼容
            msg.put(reasoningField, reasoning);
        }

        if (!calls.isEmpty()) {
            msg.put("tool_calls", calls);
        }
        return msg;
    }

    // 非空则先补分隔再追加小节（技能/文档共用）
    private void appendSection(StringBuilder sysMsg, String header, String content) {
        if (content == null || content.isEmpty()) return;
        if (sysMsg.length() > 0) sysMsg.append("\n\n");
        sysMsg.append(header).append("\n").append(Utils.truncate(content, llmOptions.maxDocChars, "document"));
    }

    Map<String, Object> buildToolMessage(String toolId, String toolResult) {
        Map<String, Object> toolResultMsg = new HashMap<>();
        toolResultMsg.put("role", "tool");
        toolResultMsg.put("tool_call_id", toolId);
        toolResultMsg.put("content", Utils.truncate(toolResult, llmOptions.maxToolResultChars, "tool_result"));
        return toolResultMsg;
    }

    Map<String, Object> buildSystemMessage(Collection<Skill> activeSkills) {
        StringBuilder sysMsg = new StringBuilder(systemPrompt != null ? systemPrompt : "");

        for (Skill skill : activeSkills) {
            appendSection(sysMsg, "[技能：" + skill.name() + "]", skill.instruction());
        }

        if (docs != null) {
            for (String doc : docs) {
                appendSection(sysMsg, "[参考文档]", doc);
            }
        }

        Map<String, Object> sysMsgForJson = new HashMap<>();
        sysMsgForJson.put("role", "system");
        sysMsgForJson.put("content", sysMsg.toString());
        return sysMsgForJson;
    }

    Map<String, Object> buildUserMessage(String message, Attachment[] attachments) {
        List<Object> parts = null;
        if (attachments != null && attachments.length > 0) {
            parts = new ArrayList<>();

            Map<String, Object> textPart = new HashMap<>();
            textPart.put("type", "text");
            textPart.put("text", message);
            parts.add(textPart);

            for (Attachment attach : attachments) {
                if (attach instanceof ImageAttachment) {
                    parts.add(getImagePart((ImageAttachment) attach, imageDetail));
                }
            }
        }

        Map<String, Object> userMsg = new HashMap<>();
        userMsg.put("role", "user");
        userMsg.put("content", parts != null ? parts : message);
        return userMsg;
    }

    Map<String, Object> buildUserMessageForMaxToolIterations() {
        return buildUserMessage("已达工具调用次数上限，停止继续执行工具，无论数据是否充分，请给出最后结论并提醒工具调用次数已达上限。", null);
    }

    private Map<String, Object> getImagePart(ImageAttachment image, ImageDetail imageDetail) {
        Map<String, Object> imageUrl = new HashMap<>();
        String mimeType = image.mimeType != null ? image.mimeType : "image/jpeg";
        imageUrl.put("url", "data:" + mimeType + ";base64," + image.base64);
        if (imageDetail != null) {
            imageUrl.put("detail", imageDetail.name());
        }

        Map<String, Object> imagePart = new HashMap<>();
        imagePart.put("type", "image_url");
        imagePart.put("image_url", imageUrl);
        return imagePart;
    }

    /**
     * 兼容 OpenAI 兼容接口中 content 为字符串或数组（多模态 delta：[{type:text,text:...}]）的两种返回格式。
     */
    String extractText(Object content) {
        if (content == null) return null;
        if (content instanceof String) return (String) content;
        if (content instanceof List) {
            StringBuilder sb = new StringBuilder();
            for (Object item : (List<?>) content) {
                if (item instanceof Map) {
                    Object text = ((Map<?, ?>) item).get("text");
                    if (text instanceof String) {
                        sb.append((String) text);
                    }
                }
            }
            return sb.length() > 0 ? sb.toString() : null;
        }
        return String.valueOf(content);
    }
}
