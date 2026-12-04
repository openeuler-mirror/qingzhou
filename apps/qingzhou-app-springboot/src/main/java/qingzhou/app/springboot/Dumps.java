package qingzhou.app.springboot;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import qingzhou.api.InputType;
import qingzhou.api.Request;
import qingzhou.api.action.Delete;
import qingzhou.api.action.Download;
import qingzhou.api.action.Page;
import qingzhou.api.action.Show;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelAction;
import qingzhou.api.annotations.ModelField;

/**
 * 诊断转储：线程转储、类直方图、VM 信息、堆信息与类加载器统计。
 * 生成的文件落在应用私有临时目录，可在列表查看、下载或删除。
 * 堆转储需长时间 STW 与大量磁盘，由运维在明确窗口后用 jmap/jcmd 单独执行，平台侧不提供。
 */
@Model(code = "dump", menu = "diagnose", order = 1, icon = "Files",
        name = {"诊断转储", "en:Dumps"},
        info = {"生成线程转储、类直方图、VM 信息等文本转储并下载", "en:Generate thread dump, class histogram, VM info and other text dumps"})
public class Dumps extends SpringBootListModel implements Page, Show, Download, Delete {

    @ModelField(id = true, list = true, name = {"文件名", "en:File Name"}, info = {"转储文件名", "en:Dump file name"})
    public String fileName;
    @ModelField(name = {"类型", "en:Type"}, info = {"转储类型", "en:Dump type"}, list = true)
    public String type;
    @ModelField(name = {"生成时间", "en:Created"}, info = {"文件生成时间", "en:File creation time"}, list = true)
    public String createdTime;
    @ModelField(name = {"大小", "en:Size"}, info = {"文件大小", "en:File size"}, list = true)
    public String sizeText;
    @ModelField(name = {"内容", "en:Content"}, info = {"文本转储内容（仅展示尾部）", "en:Text dump content (tail)"}, show = true, input_type = InputType.textarea)
    public String content;

    @Override
    protected List<Map<String, String>> loadData() {
        List<Map<String, String>> rows = new ArrayList<>();
        File[] files = dumpsDir().listFiles(File::isFile);
        if (files == null) return rows;
        for (File file : files) {
            Map<String, String> row = new LinkedHashMap<>();
            row.put("fileName", file.getName());
            row.put("type", typeOf(file.getName()));
            row.put("createdTime", DateKit.format(new java.util.Date(file.lastModified())));
            row.put("sizeText", size(file.length()));
            rows.add(row);
        }
        rows.sort(Comparator.comparing((Map<String, String> row) -> row.get("createdTime")).reversed());
        return rows;
    }

    @Override
    protected String idKey() {
        return "fileName";
    }

    @Override
    public Map<String, String> show(String id) throws Exception {
        File file = new File(dumpsDir(), id);
        if (!file.isFile()) return null;
        Map<String, String> row = new LinkedHashMap<>();
        row.put("fileName", file.getName());
        row.put("type", typeOf(file.getName()));
        row.put("createdTime", DateKit.format(new java.util.Date(file.lastModified())));
        row.put("sizeText", size(file.length()));
        try {
            row.put("content", readTail(file.toPath()));
        } catch (IOException e) {
            throw new IllegalStateException("读取转储文件失败: " + file, e);
        }
        return row;
    }

    @Override
    public File file(String id) {
        return dumpsDir();
    }

    @Override
    public void delete(String id) {
        File file = new File(dumpsDir(), id);
        if (!file.getName().equals(id) || !file.isFile()) {
            throw new IllegalArgumentException("非法的转储文件: " + id);
        }
        if (!file.delete()) throw new IllegalStateException("删除转储文件失败: " + id);
    }

    @ModelAction(code = "threadDump", list_head = true, icon = "Document",
            name = {"线程转储", "en:Thread Dump"},
            info = {"生成带锁信息的完整线程转储。", "en:Generate a full thread dump with lock information."})
    public void threadDump(Request request) throws Exception {
        String text = read((server, properties, pid) -> Diagnostics.diagnostic(server, "threadPrint", "-l"));
        File file = write("thread", "txt", text);
        request.getResponse().success(true).message("已生成线程转储: " + file.getName());
    }

    @ModelAction(code = "classHistogram", list_head = true, icon = "Histogram",
            confirm = {"类直方图默认（classHistogramAll=false）会先触发一次 Full GC，且可能随堆大小停顿；确认生成？", "en:Default mode (classHistogramAll=false) triggers a full GC and may pause the JVM. Continue?"},
            name = {"类直方图", "en:Class Histogram"},
            info = {"生成类实例数量与占用排行；配置 classHistogramAll=true 可跳过 Full GC 并包含不可达对象。", "en:Generate class histogram; set classHistogramAll=true to skip the full GC and include unreachable objects."})
    public void classHistogram(Request request) throws Exception {
        boolean all = classHistogramAll();
        String text = read((server, properties, pid) -> all
                ? Diagnostics.diagnostic(server, "gcClassHistogram", "-all")
                : Diagnostics.diagnostic(server, "gcClassHistogram"));
        File file = write("histogram", "txt", text);
        request.getResponse().success(true).message("已生成类直方图: " + file.getName() + "（all=" + all + "）");
    }

    /**
     * 默认 false：只看存活对象，但 HotSpot 会先做一次 Full GC（jcmd 标注 Impact: High）。
     * 实例配置 app~<包符号名>.classHistogramAll=true 时传 -all，跳过 Full GC，代价是包含不可达对象。
     */
    private boolean classHistogramAll() {
        Map<String, String> config = getAppContext().getAppConfig();
        String value = config == null ? null : config.get("classHistogramAll");
        return "true".equalsIgnoreCase(value == null ? "" : value.trim());
    }

    @ModelAction(code = "vmInfo", list_head = true, icon = "InfoFilled",
            name = {"VM 信息", "en:VM Info"},
            info = {"生成包含启动参数、系统属性、堆与线程概况的 VM 信息。", "en:Generate VM info including arguments, properties, heap and threads."})
    public void vmInfo(Request request) throws Exception {
        String text = read((server, properties, pid) -> Diagnostics.diagnostic(server, "vmInfo"));
        File file = write("vminfo", "txt", text);
        request.getResponse().success(true).message("已生成 VM 信息: " + file.getName());
    }

    @ModelAction(code = "heapInfo", list_head = true, icon = "InfoFilled",
            name = {"堆信息", "en:Heap Info"},
            info = {"生成堆分区与使用概况。", "en:Generate heap region and usage summary."})
    public void heapInfo(Request request) throws Exception {
        String text = read((server, properties, pid) -> Diagnostics.diagnostic(server, "gcHeapInfo"));
        File file = write("heapinfo", "txt", text);
        request.getResponse().success(true).message("已生成堆信息: " + file.getName());
    }

    @ModelAction(code = "classloaderStats", list_head = true, icon = "FolderOpened",
            name = {"类加载器统计", "en:Classloader Stats"},
            info = {"生成各类加载器已加载类的统计，排查类加载器泄漏。", "en:Generate per-classloader class counts to detect leaks."})
    public void classloaderStats(Request request) throws Exception {
        String text = read((server, properties, pid) -> Diagnostics.diagnostic(server, "vmClassloaderStats"));
        File file = write("classloader", "txt", text);
        request.getResponse().success(true).message("已生成类加载器统计: " + file.getName());
    }

    @ModelAction(code = "gc", list_head = true, icon = "Refresh", confirm = {"确认触发一次 Full GC？", "en:Trigger a full GC now?"},
            name = {"执行 GC", "en:Run GC"},
            info = {"触发目标 JVM 执行一次垃圾回收。", "en:Trigger a garbage collection in the target JVM."})
    public void gc(Request request) throws Exception {
        read((server, properties, pid) -> Diagnostics.diagnostic(server, "gcRun"));
        request.getResponse().success(true).message("已触发目标 JVM 执行 GC");
    }

    private File write(String prefix, String extension, String text) throws IOException {
        File file = new File(dumpsDir(), prefix + "-" + DateKit.stamp() + "." + extension);
        Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static String typeOf(String fileName) {
        if (fileName.startsWith("thread-")) return "线程转储";
        if (fileName.startsWith("histogram-")) return "类直方图";
        if (fileName.startsWith("heapinfo-")) return "堆信息";
        if (fileName.startsWith("classloader-")) return "类加载器统计";
        if (fileName.startsWith("vminfo-")) return "VM 信息";
        return "其他";
    }

    private static String size(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.2f MB", bytes / 1024.0 / 1024.0);
    }
}
