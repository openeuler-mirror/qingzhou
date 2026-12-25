package qingzhou.llm.impl;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

import qingzhou.crypto.Crypto;
import qingzhou.http.client.*;
import qingzhou.json.Json;
import qingzhou.llm.*;

public class Utils {
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private Utils() {
    }

    public static void println(String msg) {
        System.err.println(LocalDateTime.now().format(TIME_FORMAT) + " [WARN] " + msg); // 方便TW等集成，不用 Logger 对象
    }

    public static String errorMessage(Throwable t) {
        if (t == null) return "unknown error";
        return t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
    }

    public static void sleepBackoff(int attempt) {
        int capped = Math.min(attempt, 5); // 移位封顶，防止大 attempt 休眠天文数字时长
        try {
            Thread.sleep(1000L << capped); // 指数退避：1s / 2s / 4s / 8s / 16s / 32s 封顶
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 瞬时故障状态码：429 限流与 5xx 服务端错误，指数退避后重试有意义
     */
    public static boolean isRetryableStatus(int status) {
        return status == 429 || status >= 500;
    }

    /**
     * 超过 maxChars 的文本截断并追加省略提示，避免长文本全量计入输入 token。
     * kind 为截断类别（固定字面量）：截断次数与类别是输入被压缩规模的唯一证据。
     */
    public static String truncate(String s, int maxChars, String kind) {
        if (s == null) return null;
        if (s.length() <= maxChars) return s;
        LlmMetrics.truncation(kind);
        return s.substring(0, maxChars) + "\n…（内容过长已截断，原长度 " + s.length() + " 字符）";
    }

    // 按需激活技能：required 技能恒生效，其余先词面匹配、再交由模型筛选
    public static Collection<Skill> getActiveSkills(Collection<Skill> skills, String message, ChatMemory memory, ActiveSkillCallback callback) {
        if (skills == null || skills.isEmpty()) return Collections.emptyList();


        // 因原本地的“词面相关”匹配器不够准确，故已删除，此处只保留“模型筛选”
        // 选择模型须用无技能的独立 builder，避免共享技能配置导致匹配递归
        ChatModel selectionChatModel = callback.newChatModelBuilder()
                // 技能匹配只是“开场白”，收紧超时与重试：模型异常时应快速失败并提示，而不是把用户长时间晾在“思考中”
                .connectTimeout(15_000)
                .readTimeout(60_000)
                .maxRetries(2)
                // 输出仅为技能名列表（正常几十个 token），封顶防失控输出拖慢匹配；留足余量避免截断名单
                .maxTokens(256)
                .build();
        return new ModelSkillMatcher(selectionChatModel).match(skills, message, recentContext(memory));
    }

    // 技能匹配只看本轮文本会漏判追问（如“第2页”），取最近几条历史作上下文；逐条截断控制匹配提示词规模
    private static String recentContext(ChatMemory memory) {
        if (memory == null) return null;
        List<ChatMemory.Message> messages = memory.getMessageList();
        if (messages == null || messages.isEmpty()) return null;
        int from = Math.max(0, messages.size() - 4); // 仅取最近 4 条，足够覆盖紧邻的追问
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < messages.size(); i++) {
            ChatMemory.Message m = messages.get(i);
            if (m == null || m.content() == null) continue;
            String role = m instanceof ChatMemory.UserMessage ? "用户"
                    : m instanceof ChatMemory.AssistantMessage ? "助手" : "背景";
            sb.append(role).append("：").append(truncate(m.content(), 200, "skill_match_context")).append('\n');
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    // 激活技能的 tools 随对话挂载（显式工具 baseTools 恒挂载）
    public static Map<String, Tool> getActiveTools(Collection<Skill> activeSkills, Map<String, Tool> baseTools) {
        Map<String, Tool> tools = new HashMap<>(baseTools);
        for (Skill skill : activeSkills) {
            Collection<Tool> skillTools = skill.tools();
            if (skillTools != null) skillTools.forEach(tool -> tools.put(tool.name(), tool));
        }
        return tools;
    }

    public static ToolOutcome invokeTool(ToolCallInfo toolCallInfo, Map<String, Tool> tools, Json json, Interceptor interceptor) {
        Tool tool = tools.get(toolCallInfo.getName());
        if (tool == null) return new ToolOutcome("Tool not found: " + toolCallInfo.getName(), false);

        Map<String, Object> args = null;
        if (toolCallInfo.getArguments() != null && !toolCallInfo.getArguments().isEmpty()) {
            try {
                args = json.fromJson(toolCallInfo.getArguments(), Map.class);
            } catch (Exception e) {
                // 解析失败须留痕：args 以 null 传入工具会让模型收到误导性错误，无日志则难排查
                println("failed to parse tool arguments of [" + toolCallInfo.getName() + "]: " + errorMessage(e));
            }
        }

        if (interceptor != null) {
            String msg = interceptor.interceptTool(tool.name(), args);
            if (msg != null) return new ToolOutcome(msg, false);
        }

        try {
            String content = tool.invoke(args);
            // 返回 null 表示未取到有效结果（如目标不存在），据此计入失败
            return new ToolOutcome(content, content != null);
        } catch (Exception e) {
            // 仅回传异常概要，避免把堆栈/内部路径等敏感信息暴露给模型；Error 不吞，属不可恢复错误
            return new ToolOutcome("Error: " + errorMessage(e), false);
        }
    }

    public static final class ToolOutcome {
        public final String content;
        public final boolean ok;

        ToolOutcome(String content, boolean ok) {
            this.content = content;
            this.ok = ok;
        }
    }

    public static Request newLlmRequest(Map<String, Object> llmRequest, boolean stream, ChatModelBuilderBase builder, HttpClient httpClient, Json json, Crypto crypto) throws Exception {
        Request request = httpClient.buildRequest(builder.baseUrl)
                .method(HttpMethod.POST) // 带 JSON 正文的模型接口必须显式 POST，否则会被当作无方法请求而拒绝
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + crypto.getGlobalCipher().tryDecrypt(builder.apiKey, "qingzhou-llm.api_key"))
                .header("Accept", stream ? "text/event-stream" : "application/json");
        request.body(json.toJson(llmRequest).getBytes(StandardCharsets.UTF_8));
        request.connectTimeout(builder.llmOptions.connectTimeout);
        request.readTimeout(builder.llmOptions.readTimeout);
        return request;
    }

    public interface ActiveSkillCallback {
        ChatModelBuilderBase newChatModelBuilder();
    }
}
