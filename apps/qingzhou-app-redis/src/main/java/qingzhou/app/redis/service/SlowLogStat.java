package qingzhou.app.redis.service;

import java.text.SimpleDateFormat;
import java.util.*;

import qingzhou.api.action.Page;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;
import qingzhou.app.redis.RedisModelBase;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.resps.Slowlog;

@Model(code = "slowLogStat", icon = "DataAnalysis", menu = "redis-monitor", order = 5, roles = "viewer,operator,admin",
        name = {"慢查询分析", "en:Slow Log Analysis"},
        info = {"按命令聚合慢查询，展示次数与耗时统计，定位高频慢命令。",
                "en:Aggregate slow queries by command to locate hot slow commands."})
public class SlowLogStat extends RedisModelBase implements Page {

    @ModelField(id = true, list = true, show = true, readonly = true, name = {"命令", "en:Command"},
            info = {"聚合后的命令；子命令族保留子命令，如 config get", "en:Aggregated command; subcommand families keep subcommand, e.g. config get"})
    public String command;

    @ModelField(list = true, show = true, readonly = true, numeric = true, name = {"次数", "en:Count"},
            info = {"该命令在慢日志中的出现次数", "en:Occurrence count in slow log"})
    public String count;

    @ModelField(list = true, show = true, readonly = true, numeric = true, name = {"总耗时(微秒)", "en:Total(us)"},
            info = {"该命令累计耗时（微秒）", "en:Total duration in microseconds"})
    public String totalDuration;

    @ModelField(list = true, show = true, readonly = true, numeric = true, name = {"平均耗时(微秒)", "en:Avg(us)"},
            info = {"该命令平均耗时（微秒）", "en:Average duration in microseconds"})
    public String avgDuration;

    @ModelField(list = true, show = true, readonly = true, numeric = true, name = {"最大耗时(微秒)", "en:Max(us)"},
            info = {"该命令最大耗时（微秒）", "en:Max duration in microseconds"})
    public String maxDuration;

    @ModelField(list = true, show = true, readonly = true, name = {"最近执行", "en:Last Time"},
            info = {"最近一次执行时间", "en:Time of the latest execution"})
    public String lastTime;

    /** 子命令族：聚合时保留子命令，避免 config get / config set 被混为一谈。 */
    private static final Set<String> SUBCOMMAND_FAMILIES = new HashSet<>(Arrays.asList(
            "config", "cluster", "client", "debug", "memory", "module", "object",
            "acl", "slowlog", "script", "function", "latency", "pubsub", "command", "xinfo"));

    private static final class Agg {
        long count;
        long total;
        long max;
        long last;
    }

    @Override
    public List<String[]> page(int pageNum, int pageSize, Map<String, String> query, String[] listFields) throws Exception {
        List<Map.Entry<String, Agg>> list = aggregate();
        int start = (pageNum - 1) * pageSize;
        if (start >= list.size()) return new ArrayList<>();
        int end = Math.min(start + pageSize, list.size());

        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        List<String[]> rows = new ArrayList<>();
        for (int i = start; i < end; i++) {
            Map.Entry<String, Agg> e = list.get(i);
            Agg a = e.getValue();
            rows.add(new String[]{
                    e.getKey(),
                    String.valueOf(a.count),
                    String.valueOf(a.total),
                    String.valueOf(a.count > 0 ? a.total / a.count : 0),
                    String.valueOf(a.max),
                    sdf.format(new Date(a.last * 1000))
            });
        }
        return rows;
    }

    @Override
    public int total(Map<String, String> query) {
        return aggregate().size();
    }

    @Override
    public boolean contains(String id) {
        if (id == null || id.isEmpty()) return false;
        for (Map.Entry<String, Agg> e : aggregate()) {
            if (id.equals(e.getKey())) return true;
        }
        return false;
    }

    /** 收集当前实例（含集群各节点）全部慢日志并按命令聚合，按总耗时降序。 */
    private List<Map.Entry<String, Agg>> aggregate() {
        Map<String, Agg> aggMap = new LinkedHashMap<>();
        List<Slowlog> logs = new ArrayList<>();
        if (getRedisUtil().isCluster()) {
            getRedisUtil().executeOnAllClusterNodes(jedis -> collect(jedis, logs));
        } else {
            getRedisUtil().execute(jedis -> {
                collect(jedis, logs);
                return null;
            });
        }
        for (Slowlog log : logs) {
            List<String> args = log.getArgs();
            if (args == null || args.isEmpty()) continue;
            String key = commandKey(args);
            Agg agg = aggMap.computeIfAbsent(key, k -> new Agg());
            agg.count++;
            agg.total += log.getExecutionTime();
            agg.max = Math.max(agg.max, log.getExecutionTime());
            agg.last = Math.max(agg.last, log.getTimeStamp());
        }
        List<Map.Entry<String, Agg>> list = new ArrayList<>(aggMap.entrySet());
        list.sort((a, b) -> Long.compare(b.getValue().total, a.getValue().total));
        return list;
    }

    private void collect(Jedis jedis, List<Slowlog> collector) {
        List<Slowlog> logs = jedis.slowlogGet(128);
        if (logs != null) collector.addAll(logs);
    }

    private String commandKey(List<String> args) {
        String cmd = args.get(0);
        if (args.size() > 1 && SUBCOMMAND_FAMILIES.contains(cmd.toLowerCase())) {
            return cmd + " " + args.get(1);
        }
        return cmd;
    }
}
