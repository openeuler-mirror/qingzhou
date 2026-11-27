package qingzhou.ai.agent;

/**
 * Agent 能力对外入口：提交目标后返回任务 id，执行与连接生命周期解耦，进度与结果经 {@link #get} 拉取。
 */
public interface AgentService {
    /**
     * @return 任务 id，提交即视为已受理（排队满时对应任务状态为 FAILED）
     */
    String submit(String goal);

    AgentTask get(String taskId);

    boolean cancel(String taskId);
}
