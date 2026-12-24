package qingzhou.app.demo;

import java.io.File;
import java.util.*;

import qingzhou.api.*;
import qingzhou.api.action.Page;
import qingzhou.api.action.Show;
import qingzhou.api.annotations.*;

/**
 * 磁盘分区监视：演示「多条记录 + 行级监视」的模型形态。
 * <p>
 * 每条记录对应一个文件系统挂载点，行级 {@code monitor} 动作按记录身份返回该挂载点的容量指标。
 * 记录身份用 URL 安全的短键（Windows 盘符字母，其余按序号），避免挂载点路径进 URL 带来的转义问题。
 */
@Model(code = "disk", order = 3, icon = "Coin", menu = "monitor",
        name = {"磁盘", "en:Disk"}, info = {"文件系统挂载点的容量与使用率监视", "en:Capacity and usage of file system mounts"})
public class Disk extends ModelBase implements Page, Show {

    @ModelField(id = true, list = true, show = true, readonly = true, name = {"盘符", "en:Drive"}, info = {"磁盘标识", "en:Disk identifier"})
    public String drive;
    @ModelField(list = true, show = true, readonly = true, name = {"挂载点", "en:Mount"}, info = {"文件系统挂载点", "en:File system mount point"})
    public String mount;
    @ModelField(list = true, show = true, readonly = true, numeric = true, name = {"总容量(GB)", "en:Total (GB)"}, info = {"总容量", "en:Total capacity"})
    public String total;
    @ModelField(list = true, show = true, readonly = true, numeric = true, name = {"可用(GB)", "en:Free (GB)"}, info = {"可用容量", "en:Free capacity"})
    public String free;

    @ModelField(name = {"统计时间", "en:Stats Time"}, info = {"监控数据采集时间", "en:Statistics generation time"}, field_type = FieldType.monitor, overview = "dashboard", group = "Basic")
    public String statsTime;
    @ModelField(name = {"总容量(GB)", "en:Total (GB)"}, field_type = FieldType.monitor, overview = "dashboard", numeric = true, chart_type = ChartType.stat, group = "Capacity")
    public String totalGb;
    @ModelField(name = {"已用(GB)", "en:Used (GB)"}, field_type = FieldType.monitor, overview = "dashboard", numeric = true, chart_type = ChartType.bar, group = "Capacity")
    public String usedGb;
    @ModelField(name = {"可用(GB)", "en:Free (GB)"}, field_type = FieldType.monitor, overview = "dashboard", numeric = true, chart_type = ChartType.bar, group = "Capacity")
    public String freeGb;
    @ModelField(name = {"使用率(%)", "en:Used (%)"}, field_type = FieldType.monitor, overview = "dashboard", numeric = true, chart_type = ChartType.gauge, group = "Capacity")
    public String usedPercent;

    private static final long GB = 1024L * 1024L * 1024L;

    @ModelAction(code = "monitor", icon = "TrendCharts", list = true,
            name = {"监视", "en:Monitor"}, info = {"查看该磁盘的实时容量指标。", "en:View realtime metrics of this disk."})
    public void monitor(Request request) {
        String id = request.getId();
        if (id == null || id.isEmpty()) id = request.getParameter("id");
        Map<String, String> row = null;
        for (Map<String, String> r : loadData()) {
            if (r.get("drive").equals(id)) {
                row = r;
                break;
            }
        }
        if (row == null) throw new IllegalArgumentException("unknown disk: " + id);

        long totalBytes = Long.parseLong(row.get("total")) * GB;
        long freeBytes = Long.parseLong(row.get("free")) * GB;
        long usedBytes = totalBytes - freeBytes;

        Map<String, String> data = new HashMap<>();
        data.put("statsTime", DateKit.now());
        data.put("totalGb", row.get("total"));
        data.put("usedGb", String.valueOf(usedBytes / GB));
        data.put("freeGb", row.get("free"));
        data.put("usedPercent", totalBytes == 0 ? "0" : String.format(Locale.ROOT, "%.1f", usedBytes * 100.0 / totalBytes));
        request.getResponse().data(data);
    }

    @Override
    public List<String[]> page(int pageNum, int pageSize, Map<String, String> query, String[] listFields) {
        List<Map<String, String>> rows = filter(query);
        int from = Math.min(rows.size(), (pageNum - 1) * pageSize);
        int to = Math.min(rows.size(), from + pageSize);
        List<String[]> result = new ArrayList<>();
        for (int i = from; i < to; i++) {
            Map<String, String> row = rows.get(i);
            String[] cells = new String[listFields.length];
            for (int j = 0; j < listFields.length; j++) {
                String value = row.get(listFields[j]);
                cells[j] = value == null ? "" : value;
            }
            result.add(cells);
        }
        return result;
    }

    @Override
    public int total(Map<String, String> query) {
        return filter(query).size();
    }

    @Override
    public boolean contains(String id) {
        for (Map<String, String> row : loadData()) {
            if (row.get("drive").equals(id)) return true;
        }
        return false;
    }

    @Override
    public Map<String, String> show(String id) {
        for (Map<String, String> row : loadData()) {
            if (row.get("drive").equals(id)) return row;
        }
        throw new IllegalArgumentException("unknown disk: " + id);
    }

    private List<Map<String, String>> filter(Map<String, String> query) {
        List<Map<String, String>> result = new ArrayList<>();
        for (Map<String, String> row : loadData()) {
            if (matches(row, query)) result.add(row);
        }
        return result;
    }

    private static boolean matches(Map<String, String> row, Map<String, String> query) {
        if (query == null || query.isEmpty()) return true;
        for (Map.Entry<String, String> entry : query.entrySet()) {
            String value = entry.getValue();
            if (value == null || value.isEmpty()) continue;
            String cell = row.get(entry.getKey());
            if (cell == null || !cell.toLowerCase().contains(value.toLowerCase())) return false;
        }
        return true;
    }

    private List<Map<String, String>> loadData() {
        List<Map<String, String>> rows = new ArrayList<>();
        File[] roots = File.listRoots();
        int index = 0;
        for (File root : roots) {
            String path = root.getPath();
            String drive = path.length() >= 2 && path.charAt(1) == ':' ? path.substring(0, 1) : "root" + index;
            Map<String, String> row = new HashMap<>();
            row.put("drive", drive);
            row.put("mount", path);
            row.put("total", String.valueOf(root.getTotalSpace() / GB));
            row.put("free", String.valueOf(root.getFreeSpace() / GB));
            rows.add(row);
            index++;
        }
        return rows;
    }
}
