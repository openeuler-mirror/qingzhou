package qingzhou.ai.agent.impl;

import qingzhou.ai.agent.AgentStatus;
import qingzhou.ai.agent.AgentTask;

/**
 * 可变任务实现，所在包不对外导出：状态只经 {@link #succeed}/{@link #fail}/{@link #cancel} 推进，
 * 且仅在 RUNNING 下生效——超时先置失败后，仍在途的模型回调不得把任务改回成功。
 */
class AgentTaskImpl implements AgentTask {
    private final String id;
    private final String goal;
    private final long createdAt = System.currentTimeMillis();

    private volatile AgentStatus status = AgentStatus.RUNNING;
    private volatile String result;
    private volatile String error;

    AgentTaskImpl(String id, String goal) {
        this.id = id;
        this.goal = goal;
    }

    @Override
    public String getId() {
        return id;
    }

    @Override
    public String getGoal() {
        return goal;
    }

    @Override
    public long getCreatedAt() {
        return createdAt;
    }

    @Override
    public AgentStatus getStatus() {
        return status;
    }

    @Override
    public String getResult() {
        return result;
    }

    @Override
    public String getError() {
        return error;
    }

    // 返回是否真正推进了状态：调用方据此计数，避免终态之后迟到的回调被重复计入
    boolean succeed(String result) {
        if (!isRunning()) return false;
        this.result = result;
        endTask(AgentStatus.SUCCEEDED, null);
        return true;
    }

    boolean fail(String error) {
        if (!isRunning()) return false;
        endTask(AgentStatus.FAILED, error);
        return true;
    }

    boolean cancel() {
        if (!isRunning()) return false;
        endTask(AgentStatus.CANCELLED, null);
        return true;
    }

    // 包内可见：不参与 JSON 序列化，任务视图不额外暴露冗余布尔字段
    boolean isRunning() {
        return status == AgentStatus.RUNNING;
    }

    // status 是 volatile 的收尾写：读侧据此看到的 result/error 不会落后于状态
    private void endTask(AgentStatus status, String error) {
        this.status = status;
        this.error = error;
    }
}
