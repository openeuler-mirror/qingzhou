package qingzhou.app.redis.service;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import qingzhou.api.Request;
import qingzhou.api.action.Delete;
import qingzhou.api.action.Page;
import qingzhou.api.action.Show;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelAction;
import qingzhou.api.annotations.ModelField;
import qingzhou.app.redis.RedisApp;
import qingzhou.app.redis.RedisModelBase;
import qingzhou.app.redis.store.model.AsyncTask;
import qingzhou.app.redis.util.AsyncTaskExecutor;

@Model(code = "asyncTask", icon = "Time", menu = "redis-ops", order = 6, roles = "viewer,operator,admin",
        name = {"任务中心", "en:Task Center"},
        info = {"后台异步任务（内存分析、诊断分析等）的执行进度与结果。", "en:Progress and results of background async tasks."})
public class AsyncTaskCenter extends RedisModelBase implements Page, Show, Delete {

    @ModelField(id = true, list = true, show = true, readonly = true, name = {"任务 ID", "en:Task ID"},
            info = {"任务唯一标识", "en:Unique task ID"})
    public String id;

    @ModelField(list = true, show = true, search = true, name = {"任务名称", "en:Name"},
            info = {"任务名称", "en:Task name"})
    public String name;

    @ModelField(list = true, show = true, name = {"类型", "en:Type"},
            info = {"任务类型", "en:Task type"})
    public String type;

    @ModelField(list = true, show = true,
            color = {"排队中:#909399", "执行中:#409EFF", "已完成:#67C23A", "失败:#F56C6C", "已取消:#909399"},
            name = {"状态", "en:Status"}, info = {"任务状态", "en:Task status"})
    public String status;

    @ModelField(list = true, show = true, name = {"进度", "en:Progress"},
            info = {"任务进度", "en:Task progress"})
    public String progress;

    @ModelField(show = true, name = {"错误信息", "en:Error"},
            info = {"失败原因", "en:Failure reason"})
    public String error;

    @ModelField(list = true, show = true, name = {"实例", "en:Instance"},
            info = {"所属 Redis 实例", "en:Redis instance"})
    public String instanceName;

    @ModelField(list = true, show = true, name = {"开始时间", "en:Start Time"},
            info = {"任务开始时间", "en:Task start time"})
    public String startTime;

    @ModelField(show = true, name = {"结束时间", "en:End Time"},
            info = {"任务结束时间", "en:Task end time"})
    public String endTime;

    private static final SimpleDateFormat TIME_FORMAT = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");

    @Override
    public List<String[]> page(int pageNum, int pageSize, Map<String, String> query, String[] listFields) throws Exception {
        List<AsyncTask> tasks = RedisApp.getAsyncTaskStore().list();
        String searchName = query != null ? query.get("name") : null;
        List<AsyncTask> filtered = new ArrayList<>();
        for (AsyncTask task : tasks) {
            if (searchName == null || searchName.isEmpty()
                    || (task.getName() != null && task.getName().toLowerCase().contains(searchName.toLowerCase()))) {
                filtered.add(task);
            }
        }

        int start = (pageNum - 1) * pageSize;
        if (start >= filtered.size()) {
            return new ArrayList<>();
        }
        int end = Math.min(start + pageSize, filtered.size());
        List<String[]> rows = new ArrayList<>();
        for (AsyncTask task : filtered.subList(start, end)) {
            Map<String, String> data = toMap(task);
            String[] values = new String[listFields.length];
            for (int i = 0; i < listFields.length; i++) {
                values[i] = data.getOrDefault(listFields[i], "");
            }
            rows.add(values);
        }
        return rows;
    }

    @Override
    public int total(Map<String, String> query) {
        String searchName = query != null ? query.get("name") : null;
        List<AsyncTask> tasks = RedisApp.getAsyncTaskStore().list();
        if (searchName == null || searchName.isEmpty()) {
            return tasks.size();
        }
        int count = 0;
        for (AsyncTask task : tasks) {
            if (task.getName() != null && task.getName().toLowerCase().contains(searchName.toLowerCase())) {
                count++;
            }
        }
        return count;
    }

    @Override
    public boolean contains(String id) {
        return RedisApp.getAsyncTaskStore().get(id) != null;
    }

    @Override
    public Map<String, String> show(String id) throws Exception {
        AsyncTask task = RedisApp.getAsyncTaskStore().get(id);
        if (task == null) {
            throw new Exception("任务不存在: " + id);
        }
        return toMap(task);
    }

    @Override
    public void delete(String id) throws Exception {
        RedisApp.getAsyncTaskStore().remove(id);
    }

    @ModelAction(code = "cancel", icon = "CircleClose", name = {"取消任务", "en:Cancel Task"},
            display = "status==排队中|status==执行中",
            info = {"中断尚未完成的任务", "en:Interrupt the task if it is still running"},
            roles = "operator,admin",
            confirm = {"确认取消该任务？执行中的操作会被中断", "en:Confirm cancelling this task?"})
    public void cancelTask(Request request) throws Exception {
        String id = request.getId();
        AsyncTask task = RedisApp.getAsyncTaskStore().get(id);
        if (task == null) {
            throw new Exception("任务不存在: " + id);
        }
        if (!AsyncTaskExecutor.cancel(RedisApp.getAsyncTaskStore(), id, "任务已被手动取消")) {
            throw new Exception("任务已结束，无法取消");
        }
    }

    @ModelAction(name = {"清除已完成", "en:Clear Finished"}, list_head = true, roles = "admin",
            info = {"清除所有已完成或失败的任务记录", "en:Remove finished or failed task records"})
    public void clearFinished(Request request) {
        RedisApp.getAsyncTaskStore().removeFinished();
    }

    private String[] toArray(AsyncTask task) {
        return new String[]{
                task.getId(),
                task.getName() != null ? task.getName() : "",
                task.getType() != null ? task.getType() : "",
                task.getStatus() != null ? task.getStatus() : "",
                task.getProgress() != null ? task.getProgress() : "",
                task.getInstanceName() != null ? task.getInstanceName() : "",
                task.getStartTime() > 0 ? TIME_FORMAT.format(new Date(task.getStartTime())) : ""
        };
    }

    private Map<String, String> toMap(AsyncTask task) {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("id", task.getId());
        data.put("name", task.getName() != null ? task.getName() : "");
        data.put("type", task.getType() != null ? task.getType() : "");
        data.put("status", task.getStatus() != null ? task.getStatus() : "");
        data.put("progress", task.getProgress() != null ? task.getProgress() : "");
        data.put("error", task.getError() != null ? task.getError() : "");
        data.put("instanceName", task.getInstanceName() != null ? task.getInstanceName() : "");
        data.put("startTime", task.getStartTime() > 0 ? TIME_FORMAT.format(new Date(task.getStartTime())) : "");
        data.put("endTime", task.getEndTime() > 0 ? TIME_FORMAT.format(new Date(task.getEndTime())) : "");
        return data;
    }
}
