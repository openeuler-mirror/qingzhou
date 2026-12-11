package qingzhou.audit;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * 审计日志查询：按时间范围只打开对应日期的日志文件，逐行解析、筛选，按时间从新到旧分页。
 * 日志由日志组件按天滚动写入（文件名形如 audit_2026-12-08_0.log，轮转后压缩为 .gz），这里只读不改。
 *
 * <p>审计日志只记录登录和修改操作，数据量小，所以整段扫一遍以保证总条数是准确的；
 * 内存里只保留当前页及其之前的 offset 条（上限仍是 {@link #MAX_MATCHES}），不把全部命中驻留，也不再整份读入文件。
 * 收集到 {@link #MAX_MATCHES} 条或用时超过截止时间时停止，并标记为不完整。</p>
 *
 * <p>驻留量随 <code>offset+limit</code> 增长，深页（翻到几百页之后）仍可能接近上限，与改动前同为该量级；
 * 若要深页也恒定，可加一次预扫描先取总条数、再重扫只取本页，代价是深页查询 CPU 翻倍。</p>
 *
 * <p>行格式与 {@code qingzhou.logger.audit.AuditEvent#toLogLine} 的序列化是一份契约：
 * 本类解析时须与其保持字段名、转义规则一致，改动任一侧都需同步核对。</p>
 */
final class AuditLogReader {
    private static final Pattern FILE_DATE_PATTERN = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final DateTimeFormatter FILE_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter LINE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    /**
     * 一次查询最多收集的记录数，超出后停止
     */
    private static final int MAX_MATCHES = 100_000;

    private final File dir;
    private final String prefix;
    private final String suffix;

    AuditLogReader(File dir, String fileNameTemplate) {
        this.dir = dir;
        int first = fileNameTemplate.indexOf('{');
        int last = fileNameTemplate.lastIndexOf('}');
        this.prefix = fileNameTemplate.substring(0, first);
        this.suffix = fileNameTemplate.substring(last + 1);
    }

    /**
     * 查询审计记录。actor、action、result 传 null 表示不限；keyword 不区分大小写，匹配整行的任意位置。
     *
     * @param offset         跳过的记录数（分页用）
     * @param limit          最多返回的记录数
     * @param deadlineMillis 超过这个时刻就停止读取（毫秒时间戳）
     */
    Result query(long from, long to,
                 String actor, String action, String result,
                 String keyword,
                 long offset, int limit,
                 long deadlineMillis) throws IOException {
        String kw = keyword == null ? null : keyword.toLowerCase(Locale.ROOT);
        // 只留要返回的那一段：页首之前的命中仅计数，不驻留；深页最坏仍受 MAX_MATCHES 约束
        int windowSize = (int) Math.min(offset + limit, MAX_MATCHES);
        ArrayDeque<Map<String, Object>> window = new ArrayDeque<>(Math.min(windowSize, 1024));
        int total = 0;
        boolean truncated = false;

        for (File file : listFiles(from, to)) {
            // 日志按时间先后追加，顺序读到尾即"从旧到新"，最后整体反转得到展示所需的新在前
            try (BufferedReader reader = open(file)) {
                for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                    if (System.currentTimeMillis() > deadlineMillis || total >= MAX_MATCHES) {
                        truncated = true;
                        break;
                    }
                    // 关键字先于解析：判定集合不变，省掉不匹配行的建表开销
                    if (kw != null && !line.toLowerCase(Locale.ROOT).contains(kw)) continue;

                    Map<String, Object> entry = parseLine(line);
                    if (entry == null) continue;

                    long time = (Long) entry.get("time");
                    if (time < from || time > to) continue;

                    if (!matches(entry.get("actor"), actor)
                            || !matches(entry.get("action"), action)
                            || !matches(entry.get("result"), result)) continue;

                    total++;
                    if (windowSize > 0) {
                        if (window.size() == windowSize) window.removeFirst(); // 队首已不可能落进本页
                        window.addLast(entry);
                    }
                }
            }
            if (truncated) break;
        }

        // 总条数与当前页无关；offset 超出范围时当前页为空
        List<Map<String, Object>> newestFirst = new ArrayList<>(window);
        Collections.reverse(newestFirst);
        int end = (int) Math.min(offset + limit, newestFirst.size());
        int begin = (int) Math.min(offset, end);
        return new Result(new ArrayList<>(newestFirst.subList(begin, end)), total, truncated);
    }

    private static boolean matches(Object actual, String expected) {
        return expected == null || expected.equals(actual);
    }

    /**
     * 时间范围涉及的日志文件，从旧到新排列（顺序扫描，窗口只留最新的一页）。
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
            // 历史文件压缩后末尾多一个 .gz
            String name = child.getName();
            String base = name.endsWith(".gz") ? name.substring(0, name.length() - 3) : name;

            if (!base.startsWith(prefix) || !base.endsWith(suffix) || base.length() < prefix.length() + 10) continue;
            String date = base.substring(prefix.length(), prefix.length() + 10);

            if (!FILE_DATE_PATTERN.matcher(date).matches()) continue;
            if (date.compareTo(fromDate) < 0 || date.compareTo(toDate) > 0) continue;

            files.add(child);
        }

        // 文件名里日期和序号都补零，正序就是"从旧到新"
        files.sort(Comparator.comparing(File::getName));
        return files;
    }

    private static BufferedReader open(File file) throws IOException {
        InputStream fileIn = Files.newInputStream(file.toPath());
        InputStream in = file.getName().endsWith(".gz") ? new GZIPInputStream(fileIn) : fileIn;
        return new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
    }

    /**
     * 把一行审计日志解析成字段，并把 time 换成毫秒时间戳；不是完整的审计日志行时返回 null
     */
    private static Map<String, Object> parseLine(String line) {
        Map<String, Object> fields = new LinkedHashMap<>();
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
            i = j + 1;
            while (i < length && line.charAt(i) == ' ') i++;
        }

        String time = (String) fields.get("time");
        if (time == null) return null;
        try {
            fields.put("time", LocalDateTime.parse(time, LINE_TIME)
                    .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli());
        } catch (DateTimeParseException e) {
            return null;
        }
        // 结果只有 success/failure 两种；历史日志把权限拒绝记成 denied，读取时归一化为 failure（拒绝原因在 detail）
        if ("denied".equals(fields.get("result"))) fields.put("result", "failure");
        return fields;
    }

    /**
     * 查询结果。items 的每一项就是一行日志的字段，其中 time 已转成毫秒时间戳；
     * total 是符合条件的总条数，truncated 表示是否因超出条数或时间限制而没有读完整。
     */
    static final class Result {
        final List<Map<String, Object>> items;
        final int total;
        final boolean truncated;

        private Result(List<Map<String, Object>> items, int total, boolean truncated) {
            this.items = items;
            this.total = total;
            this.truncated = truncated;
        }
    }
}
