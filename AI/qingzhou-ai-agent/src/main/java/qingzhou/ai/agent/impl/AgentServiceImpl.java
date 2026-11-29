package qingzhou.ai.agent.impl;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

import org.osgi.service.component.annotations.*;
import qingzhou.ai.SkillCatalog;
import qingzhou.ai.ToolCallInterceptionService;
import qingzhou.ai.agent.AgentService;
import qingzhou.ai.agent.AgentTask;
import qingzhou.common.Configs;
import qingzhou.llm.ChatModelFactory;
import qingzhou.llm.Skill;
import qingzhou.logger.Logger;

/**
 * Agent 编排：任务受理、线程池准入、调用模型并推进任务状态。
 * <p>
 * 线程池用于限制并发在途的模型调用：worker 线程须持有到本轮结束，否则准入失效。
 * 等待期间的收敛与撤销由 {@link AgentRun} 负责。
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
    public String submit(String goal, String principal, String[] roles) {
        AgentTaskImpl task = new AgentTaskImpl(UUID.randomUUID().toString(), goal);
        AgentRun agentRun = new AgentRun(task, principal, roles);
        runs.put(task.getId(), agentRun);
        evict();
        AgentTaskMetrics.submitted();
        try {
            workers.execute(() -> run(agentRun));
        } catch (RejectedExecutionException e) { // 边界：外部提交速率可超过线程池容量
            AgentTaskMetrics.failure("rejected");
            task.fail("agent is busy, task rejected");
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
        if (agentRun == null || !agentRun.task.isRunning()) return false;
        // 先置终态再撤请求：终态之后的回调不再改变结果，撤销则让在途调用立刻停止消耗配额
        AgentTaskMetrics.cancelled();
        agentRun.task.cancel();
        agentRun.stop();
        return true;
    }

    private void run(AgentRun agentRun) {
        try {
            Collection<Skill> skills = skillCatalog.skills();
            chatModelFactory.newChatModelBuilder()
                    .systemPrompt(SYSTEM_PROMPT)
                    .skills(skills)
                    // 与 AiChat 同一道授权闸门：工具调用不得因入口不同而绕过角色校验
                    .interceptor((toolName, argsMap) ->
                            interceptionService.intercept(toolName, argsMap, agentRun.principal, agentRun.roles))
                    .build()
                    .chat(agentRun.task.getGoal(), agentRun);
            agentRun.awaitDone(taskTimeoutSeconds);
            if (!agentRun.task.isRunning()) return; // 已由回调或取消收敛，不重复计失败

            // 超时须真正撤掉在途请求：worker 回池后请求若继续跑，实际并发就超出线程池上限
            AgentTaskMetrics.failure("timeout");
            agentRun.stop();
            agentRun.task.fail("agent task timed out after " + taskTimeoutSeconds + "s");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            AgentTaskMetrics.failure("interrupt");
            agentRun.stop();
            agentRun.task.fail("agent task interrupted");
        } catch (Throwable t) { // 任务线程兜底：逃逸会让任务永久停在 RUNNING
            logger.error("ai agent task failed: " + agentRun.task.getId(), t);
            AgentTaskMetrics.failure("internal");
            agentRun.stop();
            agentRun.task.fail(t.getMessage() != null ? t.getMessage() : t.toString());
        }
    }

    // 任务归属的唯一判定点：他人任务与不存在的任务返回同一结果，不给出存在性差异
    private AgentRun findOwned(String taskId, String principal) {
        AgentRun agentRun = taskId == null ? null : runs.get(taskId);
        return agentRun != null && agentRun.isOwnedBy(principal) ? agentRun : null;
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
}
