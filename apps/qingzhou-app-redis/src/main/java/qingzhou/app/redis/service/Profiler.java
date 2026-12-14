package qingzhou.app.redis.service;

import java.util.*;

import qingzhou.api.action.Page;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;
import qingzhou.app.redis.RedisModelBase;

@Model(code = "profiler", icon = "Odometer", menu = "redis-monitor", order = 5, roles = "viewer,operator,admin",
        name = {"性能分析", "en:Profiler"},
        info = {"实时分析命令调用耗时（INFO commandstats），定位热点命令；集群模式下自动聚合各节点。",
                "en:Real-time command latency analysis (INFO commandstats), aggregated across cluster nodes."})
public class Profiler extends RedisModelBase implements Page {

    @ModelField(id = true, list = true, show = true, readonly = true, search = true, name = {"命令", "en:Command"},
            info = {"Redis 命令名", "en:Redis command name"})
    public String command;

    @ModelField(list = true, show = true, readonly = true, numeric = true, name = {"调用次数", "en:Calls"},
            info = {"累计调用次数", "en:Total calls"})
    public String calls;

    @ModelField(list = true, show = true, readonly = true, numeric = true, name = {"总耗时(μs)", "en:Total (μs)"},
            info = {"累计耗时（微秒）", "en:Total time in microseconds"})
    public String totalUsec;

    @ModelField(list = true, show = true, readonly = true, numeric = true, name = {"平均耗时(μs)", "en:Avg (μs)"},
            info = {"平均每次耗时（微秒）", "en:Average time per call in microseconds"})
    public String avgUsec;

    @ModelField(list = true, show = true, readonly = true, numeric = true, name = {"耗时占比(%)", "en:Share (%)"},
            info = {"该命令耗时占总耗时百分比", "en:Share of total command time"})
    public String pct;

    @Override
    public List<String[]> page(int pageNum, int pageSize, Map<String, String> query, String[] listFields) throws Exception {
        List<Map<String, String>> rows = buildRows();
        String searchCmd = query != null ? query.get("command") : null;
        if (searchCmd != null && !searchCmd.isEmpty()) {
            rows.removeIf(row -> !row.get("command").toLowerCase().contains(searchCmd.toLowerCase()));
        }
        return paginate(rows, pageNum, pageSize, listFields);
    }

    @Override
    public int total(Map<String, String> query) {
        String searchCmd = query != null ? query.get("command") : null;
        List<Map<String, String>> rows = buildRows();
        if (searchCmd == null || searchCmd.isEmpty()) return rows.size();
        return (int) rows.stream().filter(row -> row.get("command").toLowerCase().contains(searchCmd.toLowerCase())).count();
    }

    @Override
    public boolean contains(String id) {
        return aggregateCommandstats().containsKey(id);
    }

    private List<Map<String, String>> buildRows() {
        Map<String, long[]> agg = aggregateCommandstats();
        long totalUsec = 0;
        for (long[] v : agg.values()) totalUsec += v[1];

        List<Map<String, String>> rows = new ArrayList<>();
        for (Map.Entry<String, long[]> entry : agg.entrySet()) {
            long calls = entry.getValue()[0];
            long usec = entry.getValue()[1];
            Map<String, String> row = new LinkedHashMap<>();
            row.put("command", entry.getKey());
            row.put("calls", String.valueOf(calls));
            row.put("totalUsec", String.valueOf(usec));
            row.put("avgUsec", calls > 0 ? String.format("%.2f", usec * 1.0 / calls) : "0");
            row.put("pct", totalUsec > 0 ? String.format("%.2f", usec * 100.0 / totalUsec) : "0.00");
            rows.add(row);
        }
        rows.sort((a, b) -> Long.compare(
                Long.parseLong(b.get("totalUsec")), Long.parseLong(a.get("totalUsec"))));
        return rows;
    }

    /** 聚合 commandstats：cmd -> {calls, usec}，集群遍历主节点累加。 */
    private Map<String, long[]> aggregateCommandstats() {
        Map<String, long[]> agg = new LinkedHashMap<>();
        if (getRedisUtil().isCluster()) {
            getRedisUtil().executeOnAllClusterNodes(jedis -> {
                Map<String, String> stats = getRedisUtil().parseInfo("commandstats", jedis.info("commandstats"));
                synchronized (agg) {
                    mergeStats(stats, agg);
                }
            });
        } else {
            mergeStats(getRedisUtil().infoSection("commandstats"), agg);
        }
        return agg;
    }

    private void mergeStats(Map<String, String> stats, Map<String, long[]> agg) {
        if (stats == null) return;
        for (Map.Entry<String, String> entry : stats.entrySet()) {
            String key = entry.getKey();
            if (!key.startsWith("cmdstat_")) continue;
            String command = key.substring("cmdstat_".length());
            Map<String, String> kv = parseKeyValues(entry.getValue());
            long calls = parseLong(kv.get("calls"));
            long usec = parseLong(kv.get("usec"));
            long[] cur = agg.get(command);
            if (cur == null) {
                agg.put(command, new long[]{calls, usec});
            } else {
                cur[0] += calls;
                cur[1] += usec;
            }
        }
    }

    private Map<String, String> parseKeyValues(String value) {
        Map<String, String> kv = new LinkedHashMap<>();
        if (value == null) return kv;
        for (String part : value.split(",")) {
            int eq = part.indexOf('=');
            if (eq > 0) kv.put(part.substring(0, eq), part.substring(eq + 1));
        }
        return kv;
    }

    private long parseLong(String value) {
        try {
            return value == null ? 0 : Long.parseLong(value.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private List<String[]> paginate(List<Map<String, String>> rows, int pageNum, int pageSize, String[] listFields) {
        int start = (pageNum - 1) * pageSize;
        if (start >= rows.size()) return new ArrayList<>();
        int end = Math.min(start + pageSize, rows.size());
        List<String[]> result = new ArrayList<>();
        for (Map<String, String> row : rows.subList(start, end)) {
            String[] values = new String[listFields.length];
            for (int i = 0; i < listFields.length; i++) {
                values[i] = row.getOrDefault(listFields[i], "");
            }
            result.add(values);
        }
        return result;
    }
}
