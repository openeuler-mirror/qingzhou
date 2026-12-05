package qingzhou.app.springboot;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import qingzhou.api.ModelBase;
import qingzhou.logger.Logger;

/** Spring Boot 模型基类：探测结果解析、JMX 访问、列表过滤/分页与文件辅助。 */
public abstract class SpringBootModelBase extends ModelBase {
    // 单次查看读入内存的上限：转储文件可达数百 MB，全量读取会成倍占用堆内存
    protected static final int MAX_VIEW_BYTES = 2 * 1024 * 1024;

    /** 引擎探测到的目标 jar 规范路径。 */
    protected final String jarPath() {
        String path = getAppContext().getDetectedPath();
        if (path == null || path.isEmpty()) {
            throw new IllegalStateException("未探测到 Spring Boot 应用，请确认目标进程以 java -jar 方式启动");
        }
        return path;
    }

    /** 引擎每拍维护的目标 PID；进程重启后按次读取即拿到新值，无需重启应用实例。 */
    protected final long pid() {
        Long pid = getAppContext().getDetectedPid();
        if (pid == null) throw new SpringBootNotRunningException(jarPath());
        return pid;
    }

    protected final <T> T read(SpringBootProcess.Reader<T> reader) throws Exception {
        return SpringBootProcess.read(jarPath(), pid(), reader);
    }

    protected final File dumpsDir() {
        File dir = new File(getAppContext().getTempDir(), "dumps");
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IllegalStateException("无法创建转储目录: " + dir);
        }
        return dir;
    }

    /** 仅对非空查询值做大小写不敏感的包含匹配。 */
    protected final List<Map<String, String>> filterByQuery(List<Map<String, String>> data, Map<String, String> query) {
        if (query == null || query.isEmpty()) return data;
        return data.stream().filter(item -> matchesQuery(item, query)).collect(Collectors.toList());
    }

    private boolean matchesQuery(Map<String, String> item, Map<String, String> query) {
        for (Map.Entry<String, String> entry : query.entrySet()) {
            String queryValue = entry.getValue();
            if (queryValue == null || queryValue.trim().isEmpty()) continue;
            String itemValue = item.get(entry.getKey());
            if (itemValue == null || !itemValue.toLowerCase().contains(queryValue.toLowerCase())) return false;
        }
        return true;
    }

    /** 按页截取数据集并投影为 listFields 对应的字符串行。 */
    protected final List<String[]> buildListResult(List<Map<String, String>> data, int pageNum, int pageSize,
                                                   String[] listFields) {
        int fromIndex = (pageNum - 1) * pageSize;
        int endIndex = Math.min(fromIndex + pageSize, data.size());
        List<String[]> result = new ArrayList<>();
        for (int i = fromIndex; i < endIndex; i++) {
            Map<String, String> item = data.get(i);
            result.add(Arrays.stream(listFields).map(field -> item.getOrDefault(field, "")).toArray(String[]::new));
        }
        return result;
    }

    protected final void logError(String message, Throwable e) {
        Logger logger = getAppContext().getService(Logger.class);
        if (logger != null) logger.error(message, e);
    }

    /** 大文件只读尾部窗口：截断处可能落在半个字符上，跳到首个换行之后。 */
    protected static String readTail(Path file) throws IOException {
        long size = Files.size(file);
        if (size <= MAX_VIEW_BYTES) return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);

        byte[] tail = new byte[MAX_VIEW_BYTES];
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            raf.seek(size - tail.length);
            raf.readFully(tail);
        }
        int start = 0;
        while (start < tail.length && tail[start] != '\n') start++;
        start = Math.min(start + 1, tail.length);
        return "...(仅显示最后 " + (MAX_VIEW_BYTES / 1024) + " KB)\n"
                + new String(tail, start, tail.length - start, StandardCharsets.UTF_8);
    }
}
