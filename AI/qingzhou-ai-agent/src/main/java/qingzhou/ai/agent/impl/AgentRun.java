package qingzhou.ai.agent.impl;

import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import qingzhou.llm.ChatListener;

/**
 * 一次任务与模型调用之间的通道：收敛流式回调、持有取消句柄、放回 worker 席位。
 * <p>
 * 回调在模型层的后台线程执行，停止意图来自提交线程或超时，两者都须经 {@link #stop()} 撤掉在途请求，
 * 否则 worker 回池后该请求仍在消耗配额。
 */
final class AgentRun implements ChatListener {
    final AgentTaskImpl task;

    // 提交时定格的身份：工具调用的授权拦截只认此处的值，worker 线程已无请求上下文可依赖
    final String principal;
    final String[] roles;

    private final CountDownLatch finished = new CountDownLatch(1);
    private final StringBuilder answer = new StringBuilder();

    // 订阅由模型回调线程写入，停止意图由提交线程写入，故为 volatile
    private volatile Subscription subscription;
    private volatile boolean stopped;

    AgentRun(AgentTaskImpl task, String principal, String[] roles) {
        this.task = task;
        this.principal = principal;
        this.roles = roles;
    }

    boolean isOwnedBy(String principal) {
        return Objects.equals(this.principal, principal);
    }

    @Override
    public void onSubscribe(Subscription s) {
        subscription = s;
        if (stopped) s.cancel(); // 取消可能先于订阅到达：模型尚未响应时无句柄可撤，补撤于此
    }

    @Override
    public void onMessage(String content) {
        if (!stopped) answer.append(content);
    }

    @Override
    public void onComplete() {
        AgentTaskMetrics.succeeded();
        task.succeed(answer.toString());
        finished.countDown();
    }

    @Override
    public void onError(String error) {
        AgentTaskMetrics.failure("model");
        task.fail(error);
        finished.countDown();
    }

    void awaitDone(int timeoutSeconds) throws InterruptedException {
        finished.await(timeoutSeconds, TimeUnit.SECONDS);
    }

    // 幂等：超时、取消、停用打断可能同时到达，重复 countDown 与 cancel 均无副作用
    void stop() {
        stopped = true;
        Subscription s = subscription;
        if (s != null) s.cancel();
        finished.countDown();
    }
}
