package qingzhou.app.springboot;

import java.util.List;
import java.util.Map;

import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;

/**
 * 内存池明细：按堆 / 非堆分区展示用量与历史峰值，定位内存泄漏时先看这里。
 */
@Model(code = "memoryPool", menu = "jvm", order = 2, icon = "Coin",
        name = {"内存池", "en:Memory Pools"},
        info = {"目标 JVM 各内存分区用量、峰值与 GC 后残留", "en:Usage, peak and post-GC usage per memory pool"})
public class MemoryPools extends SpringBootListModel {

    @ModelField(name = {"内存池", "en:Pool"}, info = {"内存池名称", "en:Memory pool name"}, list = true, search = true)
    public String name;
    @ModelField(name = {"类型", "en:Type"}, info = {"HEAP 或 NON_HEAP", "en:HEAP or NON_HEAP"}, list = true, search = true)
    public String type;
    @ModelField(name = {"已用(MB)", "en:Used (MB)"}, info = {"当前已使用量", "en:Currently used"}, list = true, numeric = true)
    public String usedMb;
    @ModelField(name = {"已提交(MB)", "en:Committed (MB)"}, info = {"当前已提交量", "en:Currently committed"}, list = true, numeric = true)
    public String committedMb;
    @ModelField(name = {"上限(MB)", "en:Max (MB)"}, info = {"上限，未定义时留空", "en:Max, blank when undefined"}, list = true, numeric = true)
    public String maxMb;
    @ModelField(name = {"峰值已用(MB)", "en:Peak Used (MB)"}, info = {"历史峰值已用", "en:Peak used"}, list = true, numeric = true)
    public String peakUsedMb;
    @ModelField(name = {"峰值已提交(MB)", "en:Peak Committed (MB)"}, info = {"历史峰值已提交", "en:Peak committed"}, list = true, numeric = true)
    public String peakCommittedMb;
    @ModelField(name = {"GC 后已用(MB)", "en:After GC (MB)"}, info = {"最近一次 GC 后的已用量，未发生 GC 时留空", "en:Used after last GC, blank if never collected"}, list = true, numeric = true)
    public String collectionUsedMb;

    @Override
    protected List<Map<String, String>> loadData() throws Exception {
        return read((server, properties, pid) -> JvmMetrics.memoryPoolRows(server));
    }

    @Override
    protected String idKey() {
        return "name";
    }
}
