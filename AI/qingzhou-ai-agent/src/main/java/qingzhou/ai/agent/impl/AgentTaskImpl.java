package qingzhou.ai.agent.impl;

import qingzhou.ai.agent.AgentStatus;
import qingzhou.ai.agent.AgentTask;

/**
 * 一个任务的完整生命周期：对外可见的状态机 + 仅本模块使用的运行期上下文。
 * <p>
 * 状态只在 RUNNING 下推进一次——超时先置失败后，仍在途的模型回调不得把任务改回成功。
 * 终态只有一条出口：置状态的同时撤销在途调用，因此"取消"与"停止"不需要两个概念。
 * 身份、单次调用超时与在途调用不提供访问器，因此不随任务视图序列化；
 * 它们与状态同属一个任务的生命期，拆成两个类只会多一层转手。
 */
class AgentTaskImpl implements AgentTask {
    // 提交时定格的身份：工具调用的授权拦截只认此处的值，worker 线程已无请求上下文可依赖
    final String principal;
    final String[] roles;

    private final String id;
    private final String goal;
    private final long createdAt = System.currentTimeMillis();
    private final int timeoutSeconds;

    private volatile AgentStatus status = AgentStatus.RUNNING;
    private volatile String result;
    private volatile String error;

    // 当前在途调用：终态与超时都必须能撤销"正在跑的那一次"
    private volatile LlmCall current;

    AgentTaskImpl(String id, String goal, String principal, String[] roles, int timeoutSeconds) {
        this.id = id;
        this.goal = goal;
        this.principal = principal;
        this.roles = roles;
        this.timeoutSeconds = timeoutSeconds;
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

    // status 是 volatile 的收尾写：读侧据此看到的 result/error 不会落后于状态；
    // 终态即撤销：置完状态立刻撤掉在途调用，避免"置终态"与"撤请求"分两处漏配
    private void endTask(AgentStatus status, String error) {
        this.status = status;
        this.error = error;
        LlmCall call = current;
        if (call != null) call.disconnect();
    }

    // 终态下返回 null：已收敛的任务不得再发起新的模型调用
    LlmCall connectLlm() {
        if (!isRunning()) return null;

        LlmCall call = new LlmCall(timeoutSeconds);
        current = call;
        return call;
    }
}
