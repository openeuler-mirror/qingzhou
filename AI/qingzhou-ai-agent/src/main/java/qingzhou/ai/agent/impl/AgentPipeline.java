package qingzhou.ai.agent.impl;

import java.util.Set;

import qingzhou.ai.SkillCatalog;
import qingzhou.ai.ToolCallInterceptionService;
import qingzhou.llm.ChatModel;
import qingzhou.llm.ChatModelFactory;

/**
 * 任务执行：一次带工具的完整推理（计划由提示词内化在这一次里），
 * 仅在出现工具失败证据时追加一次复核修复。
 * <p>
 * 模型层的工具循环已能边观察边修正计划，另起一次"计划"调用只会让它脱离事实；
 * 复核同理，只在证据不支持结论时才值得付出一次调用。
 */
final class AgentPipeline {
    private static final String SYSTEM_PROMPT = "\n" +
            "## 身份定义\n" +
            "你是轻舟平台的运维 Agent，接收一个目标并直接交付结果，而不是提供建议\n" +
            "## 回答原则\n" +
            "准确优先：不确定时明确说明，不编造事实\n" +
            "简洁直接：先给结论，再给必要依据\n" +
            "语言跟随：用户用什么语言就用什么语言回答\n" +
            "## 内容格式\n" +
            "使用 Markdown，善用列表与代码块\n";

    private final ChatModelFactory chatModelFactory;
    private final SkillCatalog skillCatalog;
    private final ToolCallInterceptionService interceptionService;

    AgentPipeline(ChatModelFactory chatModelFactory, SkillCatalog skillCatalog,
                  ToolCallInterceptionService interceptionService) {
        this.chatModelFactory = chatModelFactory;
        this.skillCatalog = skillCatalog;
        this.interceptionService = interceptionService;
    }

    void execute(AgentTaskImpl task) throws InterruptedException {
        ChatModel model = chatModelFactory.newChatModelBuilder()
                .systemPrompt(SYSTEM_PROMPT)
                .skills(skillCatalog.skills())
                // 与 AiChat 同一道授权闸门：工具调用不得因入口不同而绕过角色校验
                .interceptor((toolName, argsMap) ->
                        interceptionService.intercept(toolName, argsMap, task.principal, task.roles))
                .build();
        String goal = task.getGoal();

        LlmCall execution = call(task, model, executePrompt(goal));
        if (execution == null) return;

        Set<String> failedTools = execution.failedTools();
        if (failedTools.isEmpty()) { // 无失败证据：正常路径不再多付一次调用
            if (task.succeed(execution.content())) AgentTaskMetrics.succeeded();
            return;
        }

        String failures = String.join("、", failedTools);
        LlmCall review = call(task, model, reviewPrompt(goal, execution.content(), failures));
        if (review == null) return;
        if (task.succeed(review.content())) AgentTaskMetrics.succeeded();
    }

    /**
     * 发起一次模型调用并等待收敛。
     *
     * @return 已收敛的调用；null 表示任务已进入终态（失败、超时或取消），调用方须立即停止后续步骤
     */
    private LlmCall call(AgentTaskImpl task, ChatModel model, String prompt) throws InterruptedException {
        LlmCall call = task.connectLlm();
        if (call == null) return null; // 已终态：不再发起新的模型调用

        model.chat(prompt, call);
        call.await();

        String error = call.error();
        if (error != null) {
            if (task.fail(error)) AgentTaskMetrics.failure("model");
            return null;
        }

        if (!call.isFinished()) {
            // 超时未收敛：置失败即撤掉在途请求，worker 回池后不会再有请求继续消耗
            if (task.fail("agent task timed out")) AgentTaskMetrics.failure("timeout");
            return null;
        }

        return call;
    }

    private static String executePrompt(String goal) {
        return "目标：" + goal + "\n" +
                "先列出达成目标所需的步骤，再逐步执行，最后直接交付结果；" +
                "计划与事实不符时以事实为准，并在结果中说明差异。";
    }

    private static String reviewPrompt(String goal, String answer, String failures) {
        return "目标：" + goal + "\n" +
                "本次结果：\n" + answer + "\n" +
                "执行中未能取得结果的工具：" + failures + "\n" +
                "先判断这些失败是否影响结论：受影响就重新调用工具取得事实后交付修正结果，未受影响就原样交付结论。\n" +
                "只输出最终结果，不要输出核对过程。";
    }
}
