package qingzhou.app.springboot;

import java.util.List;
import java.util.Map;

import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;

/**
 * 垃圾回收器明细：次数、耗时与最近一次 GC 的时长，用于判断停顿来源。
 */
@Model(code = "gc", menu = "jvm", order = 3, icon = "Refresh",
        name = {"垃圾回收", "en:Garbage Collectors"},
        info = {"各垃圾回收器的次数、耗时与最近一次 GC", "en:GC count, time and latest collection per collector"})
public class GcMonitor extends SpringBootListModel {

    @ModelField(name = {"回收器", "en:Collector"}, info = {"垃圾回收器名称", "en:Garbage collector name"}, list = true, search = true)
    public String name;
    @ModelField(name = {"次数", "en:Count"}, info = {"累计回收次数", "en:Total collection count"}, list = true, numeric = true)
    public String count;
    @ModelField(name = {"累计耗时(ms)", "en:Time (ms)"}, info = {"累计回收耗时", "en:Total collection time"}, list = true, numeric = true)
    public String timeMs;
    @ModelField(name = {"平均耗时(ms)", "en:Avg (ms)"}, info = {"单次回收平均耗时", "en:Average collection time"}, list = true, numeric = true)
    public String avgTimeMs;
    @ModelField(name = {"最近一次(ms)", "en:Last (ms)"}, info = {"最近一次回收耗时", "en:Duration of latest collection"}, list = true, numeric = true)
    public String lastDurationMs;
    @ModelField(name = {"最近结束时间", "en:Last End Time"}, info = {"最近一次回收结束时间", "en:End time of latest collection"}, list = true)
    public String lastEndTime;

    @Override
    protected List<Map<String, String>> loadData() throws Exception {
        return read((server, properties, pid) -> JvmMetrics.gcRows(server));
    }

    @Override
    protected String idKey() {
        return "name";
    }
}
