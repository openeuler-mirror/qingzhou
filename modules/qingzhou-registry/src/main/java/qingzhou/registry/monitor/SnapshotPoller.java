package qingzhou.registry.monitor;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import qingzhou.logger.Logger;
import qingzhou.monitor.api.Metric;

/**
 * 周期快照指标骨架：后台固定延迟把各目标的采集结果合并为一份只读快照，抓取端只读快照、新鲜度与失败计数，
 * 采集时延不再进入抓取端。目标枚举与单目标采集由子类提供；单目标失败只计数，不打断整轮。
 */
abstract class SnapshotPoller<T> {
    // 轮询间隔与单轮预算：预算到期即发布已完成部分，慢目标留给下一轮；两个出口共用同一档
    private static final long POLL_INTERVAL_MILLIS = 15_000;
    private static final long POLL_BUDGET_MILLIS = 10_000;

    private final AtomicLong failures = new AtomicLong();
    private volatile Set<Metric> snapshot = Collections.emptySet();
    private volatile long lastCollectedAt;
    private volatile ThreadPoolExecutor workers;
    private volatile ScheduledExecutorService poller;
    private final Set<T> inFlight = ConcurrentHashMap.newKeySet();
    private Logger logger;

    /**
     * 每轮枚举一次目标，结果用于提交采集任务与计算目标数。
     */
    protected abstract List<T> targets();

    /**
     * 采集单个目标；抛出异常由 poll 计入失败，返回结果并入快照。
     */
    protected abstract Set<Metric> collect(T target);

    // 仅在轮询线程接收本轮结果后更新目标状态，已放弃的任务即使返回也不再参与；超时与异常同样以失败回调。
    void onCollected(T target, boolean isSuccess) {
    }

    /**
     * 快照之外的全局指标（如目标数、分阶段失败），每轮并入一次；默认无。
     */
    protected Set<Metric> additionalMetrics() {
        return Collections.emptySet();
    }

    protected abstract String ageMetricName();

    protected abstract String errorsMetricName();

    protected final void start(int threadCount, String threadName, Logger logger) {
        this.logger = logger;
        workers = new ThreadPoolExecutor(threadCount, threadCount, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), runnable -> daemonThread(runnable, threadName));
        // 从未发布过快照时按激活时刻起算年龄，避免首个间隔内读数为 0
        lastCollectedAt = System.currentTimeMillis();
        poller = Executors.newSingleThreadScheduledExecutor(runnable -> daemonThread(runnable, threadName + "-poll"));
        poller.scheduleWithFixedDelay(this::poll, 0L, POLL_INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
    }

    protected final void stop() {
        if (poller != null) poller.shutdownNow();
        if (workers != null) workers.shutdown();
    }

    protected final Set<Metric> snapshotMetrics() {
        Set<Metric> metrics = new HashSet<>(snapshot);
        metrics.add(Metric.of(ageMetricName(),
                (System.currentTimeMillis() - lastCollectedAt) / 1000L, Metric.Type.GAUGE));
        metrics.add(Metric.of(errorsMetricName(), failures.get(), Metric.Type.COUNTER));
        return metrics;
    }

    private void poll() {
        ThreadPoolExecutor pool = workers;
        if (pool == null) return;
        try {
            List<T> targetList = targets();
            Set<Metric> merged = new HashSet<>();

            if (!targetList.isEmpty()) {
                // 目标长期无响应时队列只增不减：积压超过一轮容量即跳过，任务不在无界队列里无限堆积
                if (pool.getQueue().size() > pool.getMaximumPoolSize() * 4) {
                    logger.warn(getClass().getSimpleName() + " fetch backlog " + pool.getQueue().size() + ", skip this round");
                    return;
                }

                List<CompletableFuture<Set<Metric>>> tasks = new ArrayList<>(targetList.size());
                List<T> runningTargets = new ArrayList<>(targetList.size());
                for (T target : targetList) {
                    // 上轮未返回的目标本轮不再提交：cancel 打不断阻塞调用，重复提交只会叠加挂起线程
                    if (!inFlight.add(target)) continue;
                    CompletableFuture<Set<Metric>> task = CompletableFuture.supplyAsync(() -> {
                        try {
                            return collect(target);
                        } finally {
                            inFlight.remove(target);
                        }
                    }, pool);
                    tasks.add(task);
                    runningTargets.add(target);
                }

                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(POLL_BUDGET_MILLIS);
                for (int i = 0; i < tasks.size(); i++) {
                    CompletableFuture<Set<Metric>> task = tasks.get(i);
                    // 本轮预算只剔除未完成的目标，已完成的结果照常合并
                    long remaining = Math.max(0L, deadline - System.nanoTime());
                    try {
                        merged.addAll(task.get(remaining, TimeUnit.NANOSECONDS));
                        onCollected(runningTargets.get(i), true);
                    } catch (TimeoutException e) {
                        // 不取消：cancel 打不断阻塞调用，反而会让排队中的任务跳过执行，
                        // 其 finally 不再清理 inFlight，目标被永久跳过。放任自行返回，
                        // inFlight 保证同一目标不叠加提交（与 HistoryMetricsCollector 同策）。
                        onCollected(runningTargets.get(i), false);
                        failures.incrementAndGet();
                        logger.warn(getClass().getSimpleName() + " did not finish within " + POLL_BUDGET_MILLIS + "ms, skipped");
                    } catch (ExecutionException e) {
                        onCollected(runningTargets.get(i), false);
                        failures.incrementAndGet();
                        logger.warn(getClass().getSimpleName() + " collect failed: " + e.getCause());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return; // 轮询线程被停用
                    }
                }
            }

            merged.addAll(additionalMetrics());
            snapshot = Collections.unmodifiableSet(merged);
            lastCollectedAt = System.currentTimeMillis();
        } catch (Throwable t) {
            // 定时任务抛出会被调度器取消，整轮异常必须收口
            logger.warn(getClass().getSimpleName() + " poll failed: " + t);
        }
    }

    private static Thread daemonThread(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }
}
