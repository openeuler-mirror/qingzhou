package qingzhou.ai.agent.impl;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.*;

import org.osgi.service.component.annotations.*;
import qingzhou.ai.SkillCatalog;
import qingzhou.ai.ToolCallInterceptionService;
import qingzhou.ai.agent.AgentService;
import qingzhou.ai.agent.AgentTask;
import qingzhou.common.Configs;
import qingzhou.llm.ChatModelFactory;
import qingzhou.logger.Logger;

/**
 * Agent 编排：任务受理、线程池准入、把任务交给 {@link AgentPipeline} 执行。
 * <p>
 * 线程池用于限制并发在途的模型调用：worker 线程须持有到本轮结束，否则准入失效。
 * 任务的收敛与撤销由 {@link AgentTaskImpl} 负责，流程由 {@link AgentPipeline} 负责。
 */
@Component(configurationPid = "qingzhou-ai-agent", configurationPolicy = ConfigurationPolicy.REQUIRE,
        service = {AgentService.class, AgentServiceImpl.class}) // 任务表与线程池只属本类，指标出口须按实现类引用
public class AgentServiceImpl implements AgentService {
    // 任务含回答全文，按条数封顶并淘汰最早创建的一条，防止长期运行堆膨胀
    private static final int CAPACITY = 200;

    @Reference
    private Logger logger;
    @Reference
    private ChatModelFactory chatModelFactory;
    @Reference
    private SkillCatalog skillCatalog;
    @Reference
    private ToolCallInterceptionService interceptionService;

    private ThreadPoolExecutor workers;
    private int taskTimeoutSeconds;
    private AgentPipeline pipeline;

    private final Map<String, AgentTaskImpl> tasks = new ConcurrentHashMap<>();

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
        pipeline = new AgentPipeline(chatModelFactory, skillCatalog, interceptionService);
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
    public String submit(String goal, String principal, String[] roles) {
        AgentTaskImpl task = new AgentTaskImpl(UUID.randomUUID().toString(), goal, principal, roles, taskTimeoutSeconds);
        tasks.put(task.getId(), task);
        evict();
        AgentTaskMetrics.submitted();
        try {
            workers.execute(() -> start(task));
        } catch (RejectedExecutionException e) { // 边界：外部提交速率可超过线程池容量
            if (task.fail("agent is busy, task rejected")) AgentTaskMetrics.failure("rejected");
        }
        return task.getId();
    }

    @Override
    public AgentTask get(String taskId, String principal) {
        return findOwned(taskId, principal);
    }

    @Override
    public boolean cancel(String taskId, String principal) {
        AgentTaskImpl task = findOwned(taskId, principal);
        if (task == null || !task.cancel()) return false; // 置终态与撤销在途调用由任务内部一并完成
        AgentTaskMetrics.cancelled();
        return true;
    }

    private void start(AgentTaskImpl task) {
        try {
            if (!task.isRunning()) return; // 排队中被取消：不得再发起模型调用
            pipeline.execute(task);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (task.fail("agent task interrupted")) AgentTaskMetrics.failure("interrupt");
        } catch (Throwable t) { // 任务线程兜底：逃逸会让任务永久停在 RUNNING
            logger.error("ai agent task failed: " + task.getId(), t);
            if (task.fail(t.getMessage() != null ? t.getMessage() : t.toString()))
                AgentTaskMetrics.failure("internal");
        }
    }

    // 任务归属的唯一判定点：他人任务与不存在的任务返回同一结果，不给出存在性差异
    private AgentTaskImpl findOwned(String taskId, String principal) {
        AgentTaskImpl task = taskId == null ? null : tasks.get(taskId);
        return task != null && Objects.equals(task.principal, principal) ? task : null;
    }

    // 只淘汰终态任务：运行中的任务被移除会让结果无处落地，且其占用已被池容量限制
    private void evict() {
        while (tasks.size() > CAPACITY) {
            AgentTaskImpl oldest = null;
            for (AgentTaskImpl task : tasks.values()) {
                if (task.isRunning()) continue;
                if (oldest == null || task.getCreatedAt() < oldest.getCreatedAt()) oldest = task;
            }
            if (oldest == null) return;
            tasks.remove(oldest.getId());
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
}
