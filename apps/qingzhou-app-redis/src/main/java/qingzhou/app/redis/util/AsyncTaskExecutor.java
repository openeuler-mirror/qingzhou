package qingzhou.app.redis.util;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import qingzhou.app.redis.store.AsyncTaskStore;
import qingzhou.app.redis.store.model.AsyncTask;

/**
 * 有界后台线程池，承载重操作（内存分析、诊断分析、批量删除等），避免阻塞平台请求线程。
 * 支持任务取消（中断执行线程）与超时自动取消。
 */
public final class AsyncTaskExecutor {
    private static final int POOL_SIZE = 4;
    /** 默认任务超时：超时未完成的任务自动取消（批量删除大 Key、全量分析等重操作的上限） */
    public static final long DEFAULT_TIMEOUT_MILLIS = TimeUnit.MINUTES.toMillis(30);
    private static final AtomicInteger THREAD_INDEX = new AtomicInteger();
    private static volatile ExecutorService executor;
    private static volatile ScheduledExecutorService watchdog;
    /** 任务 ID → 执行 Future，用于取消 */
    private static final Map<String, Future<?>> FUTURES = new ConcurrentHashMap<>();

    private AsyncTaskExecutor() {
    }

    /** 任务进度回调，由任务体在执行过程中调用。 */
    public interface Progress {
        void update(String value);
    }

    /** 后台任务体，可通过 progress 上报进度。 */
    @FunctionalInterface
    public interface TaskBody {
        void run(Progress progress) throws Exception;
    }

    public static synchronized ExecutorService getExecutor() {
        if (executor == null || executor.isShutdown()) {
            executor = Executors.newFixedThreadPool(POOL_SIZE, r -> {
                Thread thread = new Thread(r, "redis-async-task-" + THREAD_INDEX.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            });
        }
        return executor;
    }

    private static synchronized ScheduledExecutorService getWatchdog() {
        if (watchdog == null || watchdog.isShutdown()) {
            watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "redis-async-watchdog");
                thread.setDaemon(true);
                return thread;
            });
        }
        return watchdog;
    }

    /** 按默认超时提交任务。 */
    public static String submit(AsyncTaskStore store, String name, String type,
                                String instanceName, TaskBody body) {
        return submit(store, name, type, instanceName, DEFAULT_TIMEOUT_MILLIS, body);
    }

    /**
     * 提交任务并立即返回任务 ID；任务在后台执行，执行结果与进度登记到 store。
     *
     * @param timeoutMillis 超时毫秒数，小于等于 0 表示不设超时
     */
    public static String submit(AsyncTaskStore store, String name, String type,
                                String instanceName, long timeoutMillis, TaskBody body) {
        String id = store.create(name, type, instanceName).getId();
        Future<?> future = getExecutor().submit(() -> {
            store.markRunning(id);
            try {
                body.run(value -> store.markProgress(id, value));
                store.markSuccess(id);
            } catch (Throwable e) {
                store.markFailed(id, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            } finally {
                FUTURES.remove(id);
            }
        });
        FUTURES.put(id, future);
        if (timeoutMillis > 0) {
            getWatchdog().schedule(() -> {
                if (!FUTURES.containsKey(id)) return;
                AsyncTask task = store.get(id);
                // 仅在任务确实还在排队/执行时才取消，避免误把「已完成」残留标记为超时取消
                if (task != null && (AsyncTaskStore.STATUS_QUEUED.equals(task.getStatus())
                        || AsyncTaskStore.STATUS_RUNNING.equals(task.getStatus()))) {
                    cancel(store, id, "任务超时（超过 " + TimeUnit.MILLISECONDS.toMinutes(timeoutMillis) + " 分钟），已自动取消");
                } else {
                    FUTURES.remove(id);
                }
            }, timeoutMillis, TimeUnit.MILLISECONDS);
        }
        return id;
    }

    /** 取消任务：中断执行线程并把状态登记为已取消；任务不存在或已结束时返回 false。 */
    public static boolean cancel(AsyncTaskStore store, String id, String reason) {
        Future<?> future = FUTURES.remove(id);
        if (future == null) {
            return false;
        }
        future.cancel(true);
        store.markCancelled(id, reason);
        return true;
    }

    public static void shutdown() {
        ExecutorService current = executor;
        if (current != null) {
            current.shutdownNow();
            executor = null;
        }
        ScheduledExecutorService currentWatchdog = watchdog;
        if (currentWatchdog != null) {
            currentWatchdog.shutdownNow();
            watchdog = null;
        }
        FUTURES.clear();
    }
}
