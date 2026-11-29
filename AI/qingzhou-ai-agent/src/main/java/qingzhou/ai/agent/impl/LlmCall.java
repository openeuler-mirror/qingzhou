package qingzhou.ai.agent.impl;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import qingzhou.llm.ChatListener;

/**
 * 一次模型调用的通道：承接流式回调、持有取消句柄、记录工具轨迹与失败证据。
 * <p>
 * 回调在模型层的后台线程执行，撤销意图来自提交线程或截止时间，两者都经 {@link #disconnect()} 撤掉在途请求。
 */
final class LlmCall implements ChatListener {
    private final int timeoutSeconds;

    private final CountDownLatch finished = new CountDownLatch(1);
    private final StringBuilder content = new StringBuilder();
    private final Set<String> failedTools = new LinkedHashSet<>();

    // 订阅由模型回调线程写入，撤销意图由提交线程写入，故为 volatile
    private volatile Subscription subscription;
    private volatile boolean aborted;
    private volatile String error;

    LlmCall(int timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    @Override
    public void onSubscribe(Subscription s) {
        subscription = s;
        if (aborted) s.cancel(); // 撤销可能先于订阅到达：模型尚未响应时无句柄可撤，补撤于此
    }

    @Override
    public void onMessage(String content) {
        if (!aborted) this.content.append(content);
    }

    @Override
    public void onToolResult(String toolCallId, String toolName, boolean ok) {
        if (!ok) failedTools.add(toolName);
    }

    @Override
    public void onComplete() {
        finished.countDown();
    }

    @Override
    public void onError(String error) {
        this.error = error;
        finished.countDown();
    }

    void await() throws InterruptedException {
        finished.await(timeoutSeconds, TimeUnit.SECONDS);
    }

    boolean isFinished() {
        return finished.getCount() == 0;
    }

    String content() {
        return content.toString();
    }

    String error() {
        return error;
    }

    // 失败证据：写发生在模型回调线程，读发生在 latch 归零之后
    Set<String> failedTools() {
        return Collections.unmodifiableSet(failedTools);
    }

    // 幂等：重复撤销与重复 countDown 均无副作用
    void disconnect() {
        aborted = true;
        Subscription s = subscription;
        if (s != null) s.cancel();
        finished.countDown();
    }
}
