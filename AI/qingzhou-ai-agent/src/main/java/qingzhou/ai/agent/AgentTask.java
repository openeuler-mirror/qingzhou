package qingzhou.ai.agent;

/**
 * 任务只读视图：调用端只能观察，状态推进由实现方在内部完成。
 */
public interface AgentTask {
    String getId();

    String getGoal();

    long getCreatedAt();

    AgentStatus getStatus();

    /**
     * 仅在 SUCCEEDED 下非空
     */
    String getResult();

    /**
     * 仅在 FAILED 下非空
     */
    String getError();
}
