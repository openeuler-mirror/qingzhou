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
 * 运行上下文的收敛与撤销由 {@link AgentRun} 负责，流程由 {@link AgentPipeline} 负责。
 */
@Component(configurationPid = "qingzhou-ai-agent", configurationPolicy = ConfigurationPolicy.REQUIRE,
        service = {AgentService.class, AgentServiceImpl.class}) // 任务表与线程池只属本类，指标出口须按实现类引用
public class AgentServiceImpl implements AgentService {
    // 任务含回答全文，按条数封顶并淘汰最早创建的一条，防止长期运行堆膨胀
    private static final int CAPACITY = 200;

    private final Map<String, AgentRun> runs = new ConcurrentHashMap<>();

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
        pipeline = new AgentPipeline(chatModelFactory, skillCatalog, interceptionService, taskTimeoutSeconds);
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
        AgentTaskImpl task = new AgentTaskImpl(UUID.randomUUID().toString(), goal);
        AgentRun agentRun = new AgentRun(task, principal, roles, taskTimeoutSeconds);
        runs.put(task.getId(), agentRun);
        evict();
        AgentTaskMetrics.submitted();
        try {
            workers.execute(() -> run(agentRun));
        } catch (RejectedExecutionException e) { // 边界：外部提交速率可超过线程池容量
            if (task.fail("agent is busy, task rejected")) AgentTaskMetrics.failure("rejected");
        }
        return task.getId();
    }

    @Override
    public AgentTask get(String taskId, String principal) {
        AgentRun agentRun = findOwned(taskId, principal);
        return agentRun == null ? null : agentRun.task;
    }

    @Override
    public boolean cancel(String taskId, String principal) {
        AgentRun agentRun = findOwned(taskId, principal);
        if (agentRun == null || !agentRun.task.cancel()) return false;
        // 先置终态再撤请求：终态之后的回调不再改变结果，撤销则让在途调用立刻停止消耗配额
        AgentTaskMetrics.cancelled();
        agentRun.stop();
        return true;
    }

    private void run(AgentRun agentRun) {
        try {
            if (!agentRun.task.isRunning()) return; // 排队中被取消：不得再发起模型调用
            pipeline.execute(agentRun);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            agentRun.stop();
            if (agentRun.task.fail("agent task interrupted")) AgentTaskMetrics.failure("interrupt");
        } catch (Throwable t) { // 任务线程兜底：逃逸会让任务永久停在 RUNNING
            logger.error("ai agent task failed: " + agentRun.task.getId(), t);
            agentRun.stop();
            if (agentRun.task.fail(t.getMessage() != null ? t.getMessage() : t.toString()))
                AgentTaskMetrics.failure("internal");
        }
    }

    // 任务归属的唯一判定点：他人任务与不存在的任务返回同一结果，不给出存在性差异
    private AgentRun findOwned(String taskId, String principal) {
        AgentRun agentRun = taskId == null ? null : runs.get(taskId);
        return agentRun != null && Objects.equals(agentRun.principal, principal) ? agentRun : null;
    }

    // 只淘汰终态任务：运行中的任务被移除会让结果无处落地，且其占用已被池容量限制
    private void evict() {
        while (runs.size() > CAPACITY) {
            AgentRun oldest = null;
            for (AgentRun agentRun : runs.values()) {
                if (agentRun.task.isRunning()) continue;
                if (oldest == null || agentRun.task.getCreatedAt() < oldest.task.getCreatedAt())
                    oldest = agentRun;
            }
            if (oldest == null) return;
            runs.remove(oldest.task.getId());
        }
    }

    // 指标入口：任务表与执行池的只读水位
    int tasksTracked() {
        return runs.size();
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
