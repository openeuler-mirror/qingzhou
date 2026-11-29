package qingzhou.ai.agent.impl;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

import org.osgi.service.component.annotations.*;
import qingzhou.ai.agent.AgentService;
import qingzhou.ai.agent.AgentTask;
import qingzhou.common.Configs;
import qingzhou.llm.ChatListener;
import qingzhou.llm.ChatModelFactory;
import qingzhou.logger.Logger;

/**
 * Agent 编排：任务受理、线程池准入、调用模型并推进任务状态。
 * <p>
 * 线程池用于限制并发在途的模型调用：worker 线程须持有到本轮结束，否则准入失效。
 */
@Component(configurationPid = "qingzhou-ai-agent", configurationPolicy = ConfigurationPolicy.REQUIRE,
        service = {AgentService.class, AgentServiceImpl.class}) // 任务表与线程池只属本类，指标出口须按实现类引用
public class AgentServiceImpl implements AgentService {
    private static final String SYSTEM_PROMPT = "\n" +
            "## 身份定义\n" +
            "你是轻舟平台的运维 Agent，接收一个目标并直接交付结果，而不是提供建议\n" +
            "## 回答原则\n" +
            "准确优先：不确定时明确说明，不编造事实\n" +
            "简洁直接：先给结论，再给必要依据\n" +
            "语言跟随：用户用什么语言就用什么语言回答\n" +
            "## 内容格式\n" +
            "使用 Markdown，善用列表与代码块\n";

    // 任务含回答全文，按条数封顶并淘汰最早创建的一条，防止长期运行堆膨胀
    private static final int CAPACITY = 200;

    private final Map<String, AgentTaskImpl> tasks = new ConcurrentHashMap<>();

    @Reference
    private Logger logger;
    @Reference
    private ChatModelFactory chatModelFactory;

    private ThreadPoolExecutor workers;
    private int taskTimeoutSeconds;

    @Activate
    public void init(Map<String, String> config) {
        Configs configs = new Configs(config);
        taskTimeoutSeconds = configs.atLeast("task_timeout_seconds", 1, 600);
        int threads = configs.atLeast("worker_threads", 1, 4);
        workers = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(configs.atLeast("worker_queue", 1, 64)),
                runnable -> {
                    Thread thread = new Thread(runnable, "qz-ai-agent-worker");
                    thread.setDaemon(true); // 守护线程：bundle 停用后不阻止进程退出
                    return thread;
                });
    }

    @Deactivate
    public void destroy() {
        List<Runnable> discarded = workers.shutdownNow();
        if (!discarded.isEmpty()) logger.warn("ai agent stopped with " + discarded.size() + " queued tasks discarded");
        try {
            if (!workers.awaitTermination(5, TimeUnit.SECONDS))
                logger.warn("ai agent workers did not terminate within 5s");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // 停用路径恢复中断位，不阻断停用
        }
    }

    @Override
    public String submit(String goal) {
        AgentTaskImpl task = new AgentTaskImpl(UUID.randomUUID().toString(), goal);
        tasks.put(task.getId(), task);
        evict();
        AgentTaskMetrics.submitted();
        try {
            workers.execute(() -> run(task));
        } catch (RejectedExecutionException e) { // 边界：外部提交速率可超过线程池容量
            AgentTaskMetrics.failure("rejected");
            task.fail("agent is busy, task rejected");
        }
        return task.getId();
    }

    @Override
    public AgentTask get(String taskId) {
        return taskId == null ? null : tasks.get(taskId);
    }

    @Override
    public boolean cancel(String taskId) {
        AgentTaskImpl task = taskId == null ? null : tasks.get(taskId);
        if (task == null || !task.isRunning()) return false;
        // 只推进状态：内核未暴露模型调用的中断句柄，在途调用不会被真正打断，其结果因终态而被丢弃
        AgentTaskMetrics.cancelled();
        task.cancel();
        return true;
    }

    private void run(AgentTaskImpl task) {
        try {
            StringBuilder answer = new StringBuilder();
            CountDownLatch finished = new CountDownLatch(1);
            chatModelFactory.newChatModelBuilder().systemPrompt(SYSTEM_PROMPT).build()
                    .chat(task.getGoal(), new ChatListener() {
                        @Override
                        public void onMessage(String content) {
                            answer.append(content);
                        }

                        @Override
                        public void onComplete() {
                            task.succeed(answer.toString());
                            finished.countDown();
                        }

                        @Override
                        public void onError(String error) {
                            AgentTaskMetrics.failure("model");
                            task.fail(error);
                            finished.countDown();
                        }
                    });

            if (!finished.await(taskTimeoutSeconds, TimeUnit.SECONDS)) {
                // 超时后 worker 仍被在途模型调用占住：该计数是并发容量被隐性吃掉的直接证据
                AgentTaskMetrics.failure("timeout");
                task.fail("agent task timed out after " + taskTimeoutSeconds + "s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            AgentTaskMetrics.failure("interrupt");
            task.fail("agent task interrupted");
        } catch (Throwable t) { // 任务线程兜底：逃逸会让任务永久停在 RUNNING
            logger.error("ai agent task failed: " + task.getId(), t);
            AgentTaskMetrics.failure("internal");
            task.fail(t.getMessage() != null ? t.getMessage() : t.toString());
        }
    }

    // 指标入口：任务表与执行池的只读水位
    int tasksTracked() {
        return tasks.size();
    }

    int workerActive() {
        return workers.getActiveCount();
    }

    int workerQueueSize() {
        return workers.getQueue().size();
    }

    long workerCompleted() {
        return workers.getCompletedTaskCount();
    }

    private void evict() {
        while (tasks.size() > CAPACITY) {
            String oldestId = null;
            long oldestAt = Long.MAX_VALUE;
            for (AgentTask task : tasks.values()) {
                if (task.getCreatedAt() < oldestAt) {
                    oldestAt = task.getCreatedAt();
                    oldestId = task.getId();
                }
            }
            if (oldestId == null) return;
            tasks.remove(oldestId);
        }
    }
}
