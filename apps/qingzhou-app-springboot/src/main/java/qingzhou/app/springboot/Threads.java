package qingzhou.app.springboot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.management.MBeanServerConnection;
import javax.management.openmbean.CompositeData;

import qingzhou.api.InputType;
import qingzhou.api.action.Page;
import qingzhou.api.action.Show;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;

/** 线程列表与详情：状态、阻塞/等待计数、锁信息、栈顶与死锁标记。 */
@Model(code = "thread", order = 3, icon = "List",
        name = {"线程", "en:Threads"},
        info = {"目标 JVM 的线程快照，死锁线程置顶", "en:Thread snapshot with deadlocked threads first"})
public class Threads extends SpringBootListModel implements Page, Show {

    @ModelField(id = true, list = true, name = {"线程 ID", "en:Thread ID"}, info = {"JVM 内部线程 ID", "en:JVM thread id"})
    public String threadId;
    @ModelField(name = {"线程名", "en:Name"}, info = {"线程名称", "en:Thread name"}, list = true, search = true)
    public String name;
    @ModelField(name = {"状态", "en:State"}, info = {"线程状态", "en:Thread state"}, list = true, search = true)
    public String state;
    @ModelField(name = {"死锁", "en:Deadlocked"}, info = {"是否处于死锁", "en:Whether deadlocked"}, list = true)
    public String deadlocked;
    @ModelField(name = {"守护", "en:Daemon"}, info = {"是否守护线程（JDK 9+ 提供）", "en:Daemon flag (JDK 9+)"}, list = true)
    public String daemon;
    @ModelField(name = {"优先级", "en:Priority"}, info = {"线程优先级（JDK 9+ 提供）", "en:Thread priority (JDK 9+)"}, list = true, numeric = true)
    public String priority;
    @ModelField(name = {"阻塞次数", "en:Blocked Count"}, info = {"进入 BLOCKED 状态的累计次数", "en:Total blocked count"}, list = true, numeric = true)
    public String blockedCount;
    @ModelField(name = {"等待次数", "en:Waited Count"}, info = {"进入 WAITING/TIMED_WAITING 的累计次数", "en:Total waited count"}, list = true, numeric = true)
    public String waitedCount;
    @ModelField(name = {"栈顶", "en:Top Frames"}, info = {"栈顶 5 帧", "en:Top 5 stack frames"}, list = true)
    public String stackTop;
    @ModelField(name = {"锁对象", "en:Lock"}, info = {"线程当前持有的锁", "en:Lock held by the thread"}, show = true)
    public String lockName;
    @ModelField(name = {"锁持有者", "en:Lock Owner"}, info = {"持有该锁的线程", "en:Owner of the lock"}, show = true)
    public String lockOwner;
    @ModelField(name = {"CPU 时间(ms)", "en:CPU Time (ms)"}, info = {"线程累计 CPU 时间", "en:Thread CPU time"}, show = true, numeric = true)
    public String cpuTimeMs;
    @ModelField(name = {"堆栈", "en:Stack Trace"}, info = {"完整调用栈", "en:Full stack trace"}, show = true, input_type = InputType.textarea)
    public String stackTrace;

    @Override
    protected List<Map<String, String>> loadData() throws Exception {
        return read((server, properties, pid) -> threadRows(server));
    }

    @Override
    protected String idKey() {
        return "threadId";
    }

    @Override
    public Map<String, String> show(String threadId) throws Exception {
        Map<String, String> row = findById(threadId);
        if (row == null) return null;
        long cpuTime = read((server, properties, pid) -> Diagnostics.threadCpuTimeMs(server, Long.parseLong(threadId)));
        if (cpuTime >= 0) row.put("cpuTimeMs", String.valueOf(cpuTime));
        return row;
    }

    private static List<Map<String, String>> threadRows(MBeanServerConnection server) throws Exception {
        Set<Long> deadlockedIds = Diagnostics.deadlockedThreadIds(server);
        List<Map<String, String>> rows = new ArrayList<>();
        for (CompositeData info : Diagnostics.threadInfos(server)) {
            Number id = (Number) info.get("threadId");
            if (id == null) continue;
            Map<String, String> row = new LinkedHashMap<>();
            row.put("threadId", String.valueOf(id.longValue()));
            row.put("name", text(info, "threadName"));
            row.put("state", text(info, "threadState"));
            row.put("deadlocked", deadlockedIds.contains(id.longValue()) ? "是" : "否");
            row.put("daemon", text(info, "daemon"));
            row.put("priority", text(info, "priority"));
            row.put("blockedCount", text(info, "blockedCount"));
            row.put("waitedCount", text(info, "waitedCount"));
            row.put("lockName", text(info, "lockName"));
            row.put("lockOwner", text(info, "lockOwnerName"));
            row.put("stackTop", frames(info, 5, " | "));
            row.put("stackTrace", frames(info, Integer.MAX_VALUE, "\n"));
            rows.add(row);
        }
        rows.sort(Comparator
                .comparing((Map<String, String> row) -> "是".equals(row.get("deadlocked")) ? 0 : 1)
                .thenComparingLong(row -> Long.parseLong(row.get("threadId"))));
        return rows;
    }

    private static String frames(CompositeData info, int limit, String separator) {
        Object value = info.get("stackTrace");
        if (!(value instanceof CompositeData[])) return "";
        CompositeData[] stack = (CompositeData[]) value;
        List<String> frames = new ArrayList<>();
        for (int i = 0; i < Math.min(limit, stack.length); i++) {
            frames.add(frame(stack[i]));
        }
        return String.join(separator, frames);
    }

    private static String frame(CompositeData frame) {
        String className = text(frame, "className");
        String methodName = text(frame, "methodName");
        String fileName = text(frame, "fileName");
        Number lineNumber = frame.containsKey("lineNumber") && frame.get("lineNumber") instanceof Number
                ? (Number) frame.get("lineNumber") : null;
        boolean isNative = Boolean.TRUE.equals(text(frame, "nativeMethod"));
        String location;
        if (isNative) {
            location = "Native Method";
        } else if (fileName.isEmpty()) {
            location = "Unknown Source";
        } else {
            location = fileName + (lineNumber == null || lineNumber.intValue() < 0 ? "" : ":" + lineNumber);
        }
        return "at " + className + "." + methodName + "(" + location + ")";
    }

    /** daemon / priority 等字段 JDK 8 的 ThreadInfo 不提供，CompositeData.get 会抛 InvalidKeyException，须先判存在。 */
    private static String text(CompositeData data, String key) {
        if (!data.getCompositeType().containsKey(key)) return "";
        Object value = data.get(key);
        return value == null ? "" : String.valueOf(value);
    }
}
