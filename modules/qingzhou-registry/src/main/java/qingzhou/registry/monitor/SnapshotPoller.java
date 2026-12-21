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

    // 轮次超时只放弃结果，实际调用退出后才释放目标。
    private final ConcurrentMap<T, Attempt> running = new ConcurrentHashMap<>();
    // 空间标识由应用提供。查询本身若阻塞，下一轮也不能重复进入同一模型的查询。
    private final Set<T> resolving = ConcurrentHashMap.newKeySet();
    private final AtomicLong failures = new AtomicLong();
    private volatile Set<Metric> snapshot = Collections.emptySet();
    private volatile long lastCollectedAt;
    private volatile ThreadPoolExecutor workers;
    private volatile ScheduledExecutorService poller;
    private Logger logger;

    /**
     * 每轮枚举一次目标，结果用于提交采集任务与计算目标数。
     */
    protected abstract List<T> targets();

    /**
     * 采集单个目标；抛出异常由 poll 计入失败，返回结果并入快照。
     */
    protected abstract Set<Metric> collect(T target);

    // 排队期间应用可能重装或切换进程。返回 null 表示原目标已不可采集。
    T currentTarget(T target, boolean refresh) {
        return target;
    }

    boolean canSwitch(T target) {
        return false;
    }

    final boolean isCollecting(T target) {
        Attempt attempt = running.get(target);
        return attempt != null && attempt.active();
    }

    // 仅在轮询线程接收本轮结果后更新目标状态，已放弃的任务即使返回也不再参与；超时与异常同样以失败回调。
    void onCollected(T target, boolean isSuccess) {
    }

    /**
     * 快照之外的全局指标（如目标数、分阶段失败），每轮并入一次；默认无。
     */
    protected Set<Metric> additionalMetrics(int targetCount) {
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

                collectRound(pool, targetList, merged);
            }

            if (pool.isShutdown()) return;
            merged.addAll(additionalMetrics(targetList.size()));
            snapshot = Collections.unmodifiableSet(merged);
            lastCollectedAt = System.currentTimeMillis();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            // 定时任务抛出会被调度器取消，整轮异常必须收口
            logger.warn(getClass().getSimpleName() + " poll failed: " + t);
        }
    }

    private void collectRound(ThreadPoolExecutor pool, List<T> targets, Set<Metric> merged)
            throws InterruptedException {
        List<Attempt> tasks = new ArrayList<>(targets.size());
        BlockingQueue<Attempt> completed = new LinkedBlockingQueue<>();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(POLL_BUDGET_MILLIS);
        try {
            for (T target : targets) {
                if (canSwitch(target) ? resolving.contains(target) : running.containsKey(target)) continue;
                Attempt task = new Attempt(pool, completed, deadline, target);
                tasks.add(task);
                pool.execute(task.future);
            }

            // 按完成顺序处理切换，不让排在前面的慢应用耗尽其他目标的剩余预算。
            int pending = tasks.size();
            while (pending > 0) {
                Attempt finished = completed.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                if (finished == null) break;
                pending--;
                if (System.nanoTime() < deadline && finished.needsRefresh()) {
                    for (ListIterator<Attempt> it = tasks.listIterator(); it.hasNext(); ) {
                        Attempt previous = it.next();
                        T target = previous.target;
                        if (target == null || previous.retried || !previous.future.isDone()) continue;
                        T current = currentTarget(target, false);
                        if (current == null || current.equals(target)) continue;
                        Attempt retry = new Attempt(pool, completed, deadline, current);
                        retry.retried = true;
                        it.set(retry);
                        pool.execute(retry.future);
                        pending++;
                    }
                }
            }
            for (Attempt task : tasks) task.merge(merged);
        } finally {
            for (Attempt task : tasks) task.future.cancel(false);
            if (!pool.getQueue().isEmpty()) pool.purge();
            completed.clear();
        }
    }

    private final class Attempt implements Callable<Set<Metric>> {
        final FutureTask<Set<Metric>> future;
        final ThreadPoolExecutor pool;
        final long deadline;
        volatile T target;
        volatile boolean started;
        volatile boolean expired;
        boolean switched;
        boolean retried;

        Attempt(ThreadPoolExecutor pool, BlockingQueue<Attempt> completed, long deadline, T target) {
            this.pool = pool;
            this.deadline = deadline;
            this.target = target;
            future = new FutureTask<Set<Metric>>(this) {
                @Override
                protected void done() {
                    if (!isCancelled()) completed.add(Attempt.this);
                }
            };
        }

        boolean active() {
            return !future.isCancelled() && !pool.isShutdown() && System.nanoTime() < deadline;
        }

        boolean needsRefresh() {
            T actual = target;
            // 其他模型可能在本任务退出和通知轮询线程之间切换了目标。
            return switched || actual != null && canSwitch(actual) && !actual.equals(currentTarget(actual, false));
        }

        private T resolve(T original) {
            if (!canSwitch(original)) return currentTarget(original, true);
            if (!resolving.add(original)) return null;
            try {
                return currentTarget(original, true);
            } finally {
                resolving.remove(original);
            }
        }

        @Override
        public Set<Metric> call() {
            // 在出队时按实际目标占位，执行前被取消的任务不持有任何标记。
            T actual = resolve(target);
            if (actual == null || running.putIfAbsent(actual, this) != null) {
                target = null;
                return Collections.emptySet();
            }
            switched = !actual.equals(target);
            target = actual;
            try {
                started = true;
                Set<Metric> result = active() ? collect(actual) : Collections.emptySet();
                if (active() && !actual.equals(currentTarget(actual, true))) switched = true;
                return result;
            } finally {
                expired = System.nanoTime() >= deadline;
                running.remove(actual, this);
            }
        }

        void merge(Set<Metric> merged) throws InterruptedException {
            // 主线的 CompletableFuture 取消只放弃结果。换用 FutureTask 后也不打断业务线程。
            boolean timeout = future.cancel(false) || expired;
            T actual = target;
            if (actual == null || !started && running.containsKey(actual)) return;
            if (timeout) {
                failures.incrementAndGet();
                logger.warn(SnapshotPoller.this.getClass().getSimpleName() + " did not finish within "
                        + POLL_BUDGET_MILLIS + "ms, skipped");
            }
            if (!actual.equals(currentTarget(actual, false))) return;
            if (!timeout) {
                try {
                    merged.addAll(future.get());
                    onCollected(actual, true);
                    return;
                } catch (ExecutionException e) {
                    failures.incrementAndGet();
                    logger.warn(SnapshotPoller.this.getClass().getSimpleName() + " collect failed: " + e.getCause());
                }
            }
            onCollected(actual, false);
        }
    }

    private static Thread daemonThread(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }
}
