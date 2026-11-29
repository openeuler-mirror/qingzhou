package qingzhou.ai.agent;

/**
 * Agent 能力对外入口：提交目标后返回任务 id，执行与连接生命周期解耦，进度与结果经 {@link #get} 拉取。
 */
public interface AgentService {
    /**
     * @param goal      目标
     * @param principal 提交者身份，工具调用的授权拦截以此判定权限
     * @param roles     提交者角色，同上
     * @return 任务 id，提交即视为已受理（排队满时对应任务状态为 FAILED）
     */
    String submit(String goal, String principal, String[] roles);

    /**
     * 任务只对提交者可见：非归属方一律按不存在处理，避免以状态差异探测他人任务。
     */
    AgentTask get(String taskId, String principal);

    boolean cancel(String taskId, String principal);
}
