package qingzhou.llm;

public interface ChatListener {
    void onMessage(String content);

    void onComplete();

    void onError(String error);

    default void onSubscribe(Subscription s) {
    }

    default void onReasoning(String content) {
    }

    default void onReasoningPause() {
    }

    default void onToolCall(String toolCallId, String toolName, String args) {
    }

    /**
     * 工具执行结果：ok=false 表示未取得有效结果（工具不存在、授权拒绝或执行异常），
     * 由调用方决定是否补救；结果正文不入此回调，避免业务数据外泄。
     */
    default void onToolResult(String toolCallId, String toolName, boolean ok) {
    }

    /**
     * 本轮请求的 token 用量统计（需服务端支持 stream_options.include_usage）。
     * 工具调用多轮时每轮回调一次，由调用方决定是否累加。
     */
    default void onUsage(int promptTokens, int completionTokens, int totalTokens) {
    }

    /**
     * 阶段状态提示：模型实现可在长耗时/静默阶段主动上报阶段语义，
     * 正在做技能匹配等前置工作（同步 LLM 调用，期间不会有任何内容事件）
     */
    default void onSkillMatch() {
    }

    interface Subscription {
        void cancel();
    }
}
