package qingzhou.ai.agent.impl;

/**
 * 一次任务的运行上下文：定格身份、持有任务级截止时间与当前在途调用。
 * <p>
 * 计划、执行、复核是多轮模型调用，取消与超时必须能作用于"当前正在跑的那一次"，
 * 否则 worker 回池后仍有请求在途，撤销也就无从谈起。
 */
final class AgentRun {
    final AgentTaskImpl task;

    // 提交时定格的身份：工具调用的授权拦截只认此处的值，worker 线程已无请求上下文可依赖
    final String principal;
    final String[] roles;

    // 任务级截止时间：多轮调用共享同一预算，避免每轮各自超时导致总耗时成倍放大
    final long deadlineMillis;

    private volatile LlmCall current;
    private volatile boolean stopped;

    AgentRun(AgentTaskImpl task, String principal, String[] roles, int timeoutSeconds) {
        this.task = task;
        this.principal = principal;
        this.roles = roles;
        this.deadlineMillis = System.currentTimeMillis() + timeoutSeconds * 1000L;
    }

    LlmCall beginCall() {
        LlmCall call = new LlmCall();
        current = call;
        return call;
    }

    // 幂等：取消、超时、停用打断可能同时到达
    void stop() {
        stopped = true;
        LlmCall call = current;
        if (call != null) call.abort();
    }

    boolean isStopped() {
        return stopped;
    }
}
