package qingzhou.app.redis.store;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import qingzhou.api.AppContext;
import qingzhou.app.redis.store.model.AsyncTask;

/**
 * 异步任务登记表：记录后台任务的状态与结果，快照落盘（重启后仍可查询历史任务）。
 * 重启时尚未完成的任务标记为失败（进程已丢失执行线程）。
 */
public class AsyncTaskStore {
    public static final String STATUS_QUEUED = "排队中";
    public static final String STATUS_RUNNING = "执行中";
    public static final String STATUS_SUCCESS = "已完成";
    public static final String STATUS_FAILED = "失败";
    public static final String STATUS_CANCELLED = "已取消";

    private static final int MAX_TASKS = 200;

    private final ConcurrentHashMap<String, AsyncTask> tasks = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();
    private SnapshotFile snapshotFile;

    /** 挂载快照文件并加载历史任务；应用启动时调用一次。 */
    public void attach(AppContext appContext) {
        this.snapshotFile = new SnapshotFile(appContext, StoreConstants.ASYNC_TASKS_FILE);
        Snapshot snapshot = snapshotFile.load(Snapshot.class);
        if (snapshot == null || snapshot.getTasks() == null) return;
        for (AsyncTask task : snapshot.getTasks()) {
            if (isRunning(task.getStatus())) {
                // 进程重启后原执行线程已不存在，未完成任务按失败处理并说明原因
                task.setStatus(STATUS_FAILED);
                task.setError("应用重启，任务中断");
                task.setEndTime(System.currentTimeMillis());
            }
            tasks.put(task.getId(), task);
        }
    }

    public AsyncTask create(String name, String type, String instanceName) {
        String id = "task-" + System.currentTimeMillis() + "-" + seq.incrementAndGet();
        AsyncTask task = new AsyncTask();
        task.setId(id);
        task.setName(name);
        task.setType(type);
        task.setInstanceName(instanceName);
        task.setStatus(STATUS_QUEUED);
        task.setProgress("等待执行");
        task.setStartTime(System.currentTimeMillis());
        tasks.put(id, task);
        trimIfNeeded();
        persist();
        return task;
    }

    public void markRunning(String id) {
        AsyncTask task = tasks.get(id);
        if (task != null) {
            task.setStatus(STATUS_RUNNING);
            task.setProgress("执行中");
            persist();
        }
    }

    public void markSuccess(String id) {
        AsyncTask task = tasks.get(id);
        if (task != null) {
            task.setStatus(STATUS_SUCCESS);
            task.setProgress("100%");
            task.setEndTime(System.currentTimeMillis());
            persist();
        }
    }

    public void markFailed(String id, String error) {
        AsyncTask task = tasks.get(id);
        if (task != null) {
            // 已被取消/超时的任务保持取消状态，线程中断异常不覆盖
            if (STATUS_CANCELLED.equals(task.getStatus())) return;
            task.setStatus(STATUS_FAILED);
            task.setProgress("0%");
            task.setError(error != null && !error.isEmpty() ? error : "未知错误");
            task.setEndTime(System.currentTimeMillis());
            persist();
        }
    }

    public void markCancelled(String id, String reason) {
        AsyncTask task = tasks.get(id);
        if (task != null) {
            task.setStatus(STATUS_CANCELLED);
            task.setError(reason);
            task.setEndTime(System.currentTimeMillis());
            persist();
        }
    }

    public void markProgress(String id, String progress) {
        AsyncTask task = tasks.get(id);
        if (task != null && task.getStatus().equals(STATUS_RUNNING)) {
            task.setProgress(progress);
            // 进度更新频繁，不逐次落盘；状态迁移时统一持久化
        }
    }

    public AsyncTask get(String id) {
        return tasks.get(id);
    }

    public List<AsyncTask> list() {
        List<AsyncTask> list = new ArrayList<>(tasks.values());
        list.sort((a, b) -> Long.compare(b.getStartTime(), a.getStartTime()));
        return list;
    }

    public void remove(String id) {
        tasks.remove(id);
        persist();
    }

    public void removeFinished() {
        tasks.entrySet().removeIf(entry -> !isRunning(entry.getValue().getStatus()));
        persist();
    }

    private boolean isRunning(String status) {
        return STATUS_QUEUED.equals(status) || STATUS_RUNNING.equals(status);
    }

    private void trimIfNeeded() {
        if (tasks.size() <= MAX_TASKS) {
            return;
        }
        // 先清掉已结束的任务
        removeFinished();
        // 仍超限则按开始时间从早到晚移除
        if (tasks.size() > MAX_TASKS) {
            List<AsyncTask> list = list();
            for (int i = MAX_TASKS; i < list.size(); i++) {
                tasks.remove(list.get(i).getId());
            }
        }
    }

    private void persist() {
        if (snapshotFile == null) return;
        Snapshot snapshot = new Snapshot();
        snapshot.setTasks(new ArrayList<>(tasks.values()));
        snapshotFile.save(snapshot);
    }

    public static class Snapshot {
        private List<AsyncTask> tasks = new ArrayList<>();

        public List<AsyncTask> getTasks() {
            return tasks;
        }

        public void setTasks(List<AsyncTask> tasks) {
            this.tasks = tasks;
        }
    }
}
