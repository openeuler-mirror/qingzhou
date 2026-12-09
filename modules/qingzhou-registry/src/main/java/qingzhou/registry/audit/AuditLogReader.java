package qingzhou.registry.audit;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * 审计日志查询：按时间范围只打开对应日期的日志文件，逐行解析、筛选，按时间从新到旧分页。
 * 日志由日志组件按天滚动写入（文件名形如 audit_2026-12-08_0.log，轮转后压缩为 .gz），这里只读不改。
 *
 * <p>审计日志只记录登录和修改操作，数据量小，所以把符合条件的记录全部读出后再分页，总条数是准确的；
 * 超过 {@link #MAX_MATCHES} 条或用时超过截止时间时停止，并标记为不完整。</p>
 */
public final class AuditLogReader {
    /** 一次查询最多收集的记录数，超出后停止 */
    public static final int MAX_MATCHES = 100_000;

    private static final DateTimeFormatter LINE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final DateTimeFormatter FILE_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final Pattern FILE_DATE_PATTERN = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    /** 一条审计记录：时间和日志行里的各个字段 */
    public static final class Entry {
        public final long time;
        public final Map<String, String> fields;

        Entry(long time, Map<String, String> fields) {
            this.time = time;
            this.fields = fields;
        }
    }

    /** 查询结果：当前页的记录、符合条件的总条数、是否因超出限制而没有读完整 */
    public static final class Result {
        public final List<Entry> entries;
        public final int total;
        public final boolean truncated;

        Result(List<Entry> entries, int total, boolean truncated) {
            this.entries = entries;
            this.total = total;
            this.truncated = truncated;
        }
    }

    private final File dir;
    // 文件名模板固定为 <前缀>{date:yyyy-MM-dd}_{count}<后缀>，这里只取前后两段，中间按日期识别
    private final String prefix;
    private final String suffix;

    public AuditLogReader(File dir, String fileNameTemplate) {
        this.dir = dir;
        int first = fileNameTemplate.indexOf('{');
        int last = fileNameTemplate.lastIndexOf('}');
        this.prefix = fileNameTemplate.substring(0, first);
        this.suffix = fileNameTemplate.substring(last + 1);
    }

    /**
     * 查询审计记录。actor、action、result 为空表示不限；keyword 不区分大小写，匹配整行的任意位置。
     *
     * @param offset         跳过的记录数（分页用）
     * @param limit          最多返回的记录数
     * @param deadlineMillis 超过这个时刻就停止读取（毫秒时间戳）
     */
    public Result query(long from, long to, String actor, String action, String result, String keyword,
                        int offset, int limit, long deadlineMillis) throws IOException {
        String kw = keyword == null || keyword.isEmpty() ? null : keyword.toLowerCase(Locale.ROOT);
        List<Entry> matched = new ArrayList<>();
        boolean truncated = false;
        for (File file : listFiles(from, to)) {
            if (truncated) break;
            List<String> lines = readLines(file);
            // 日志按时间先后写入，从最后一行往前读，得到的就是从新到旧的顺序
            for (int i = lines.size() - 1; i >= 0; i--) {
                // 定期看一眼是否超时，包括第一行
                if ((i % 256 == 0 || i == lines.size() - 1) && System.currentTimeMillis() > deadlineMillis) {
                    truncated = true;
                    break;
                }
                Entry entry = parse(lines.get(i));
                if (entry == null || entry.time < from || entry.time > to) continue;
                if (kw != null && !lines.get(i).toLowerCase(Locale.ROOT).contains(kw)) continue;
                if (!equalsOrAny(entry.fields.get("actor"), actor)) continue;
                if (!equalsOrAny(entry.fields.get("action"), action)) continue;
                if (!equalsOrAny(entry.fields.get("result"), result)) continue;
                matched.add(entry);
                if (matched.size() >= MAX_MATCHES) {
                    truncated = true;
                    break;
                }
            }
        }

        int end = Math.min(offset + limit, matched.size());
        // 总条数是读完整范围后的数量，可能与当前页无关；offset 超出范围时当前页为空
        return new Result(new ArrayList<>(matched.subList(Math.min(offset, end), end)), matched.size(), truncated);
    }

    private static boolean equalsOrAny(String actual, String expected) {
        return expected == null || expected.isEmpty() || expected.equals(actual);
    }

    /**
     * 时间范围涉及的日志文件，从新到旧排列。
     * 文件名里的日期是这个文件开始写入的日期，文件内容可能延续到次日，所以范围要往前多包含一天。
     * 正在写入的文件和它的固定名称链接（如 audit.log）内容相同，固定名称的链接不含日期，不会被读到。
     */
    private List<File> listFiles(long from, long to) {
        File[] children = dir.listFiles();
        if (children == null) return Collections.emptyList();

        ZoneId zone = ZoneId.systemDefault();
        // yyyy-MM-dd 可以直接按字符串比较大小
        String fromDate = Instant.ofEpochMilli(from).atZone(zone).toLocalDate().minusDays(1).format(FILE_DATE);
        String toDate = Instant.ofEpochMilli(to).atZone(zone).toLocalDate().format(FILE_DATE);

        List<File> files = new ArrayList<>();
        for (File child : children) {
            String name = child.getName();
            // 历史文件压缩后末尾多一个 .gz
            String base = name.endsWith(".gz") ? name.substring(0, name.length() - 3) : name;
            if (!base.startsWith(prefix) || !base.endsWith(suffix)) continue;
            if (base.length() < prefix.length() + 10) continue;
            String date = base.substring(prefix.length(), prefix.length() + 10);
            if (!FILE_DATE_PATTERN.matcher(date).matches()) continue;
            if (date.compareTo(fromDate) < 0 || date.compareTo(toDate) > 0) continue;
            files.add(child);
        }
        // 文件名里日期和序号都补零，倒序就是"从新到旧"
        files.sort((a, b) -> b.getName().compareTo(a.getName()));
        return files;
    }

    private static List<String> readLines(File file) throws IOException {
        List<String> lines = new ArrayList<>();
        try (InputStream in = Files.newInputStream(file.toPath());
             InputStream stream = file.getName().endsWith(".gz") ? new GZIPInputStream(in) : in;
             BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) lines.add(line);
        }
        return lines;
    }

    /** 把一行审计日志解析成字段；不是完整的审计日志行时返回 null */
    static Entry parse(String line) {
        Map<String, String> fields = new LinkedHashMap<>();
        int length = line.length();
        int i = 0;
        while (i < length) {
            int eq = line.indexOf('=', i);
            if (eq < 0 || eq + 1 >= length || line.charAt(eq + 1) != '"') return null;
            StringBuilder value = new StringBuilder();
            int j = eq + 2;
            boolean closed = false;
            for (; j < length; j++) {
                char c = line.charAt(j);
                if (c == '\\') {
                    if (++j >= length) return null;
                    char escaped = line.charAt(j);
                    value.append(escaped == 'n' ? '\n' : escaped == 'r' ? '\r' : escaped);
                } else if (c == '"') {
                    closed = true;
                    break;
                } else {
                    value.append(c);
                }
            }
            if (!closed) return null;
            fields.put(line.substring(i, eq), value.toString());
            j++;
            while (j < length && line.charAt(j) == ' ') j++;
            i = j;
        }

        String time = fields.get("time");
        if (time == null) return null;
        long millis;
        try {
            millis = LocalDateTime.parse(time, LINE_TIME).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        } catch (DateTimeParseException e) {
            return null;
        }
        return new Entry(millis, fields);
    }
}
