package qingzhou.app.redis.service;

import java.util.*;

import qingzhou.api.InputType;
import qingzhou.api.Request;
import qingzhou.api.action.*;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelAction;
import qingzhou.api.annotations.ModelField;
import qingzhou.app.redis.RedisApp;
import qingzhou.app.redis.RedisModelBase;

@Model(code = "serverConfig", icon = "Setting", menu = "redis-ops", order = 1, roles = "operator,admin",
        name = {"配置查看", "en:Server Config"},
        info = {"查看 Redis 服务器的运行配置参数。", "en:View Redis server runtime configuration."})
public class ServerConfig extends RedisModelBase implements Page, Show, Update, Add {


    /** 运行中不可通过 CONFIG SET 修改的参数（配置模板应用时同样校验）。 */
    static final Set<String> READONLY_CONFIGS = new HashSet<>(Arrays.asList(
            "protected-mode", "bind", "port", "tls-port",
            "unixsocket", "unixsocketperm",
            "cluster-enabled", "cluster-config-file", "cluster-node-timeout",
            "slaveof", "replicaof", "masterauth",
            "tls-cert-file", "tls-key-file", "tls-ca-cert-file"
    ));

    /** 本地内置参数字典：说明 / 默认值 / 生产建议 / 危险等级，用于详情页展示。 */
    private static final Map<String, ConfigMeta> CONFIG_DICT = buildConfigDict();

    private static Map<String, ConfigMeta> buildConfigDict() {
        Map<String, ConfigMeta> dict = new LinkedHashMap<>();
        put(dict, "maxmemory", "最大内存上限（字节）", "0（不限制）", "建议设为物理内存的 50%~70%，为系统与内存碎片留余量", "高危");
        put(dict, "maxmemory-policy", "内存淘汰策略", "noeviction", "缓存场景建议 allkeys-lru；慎用 allkeys-random", "高危");
        put(dict, "appendonly", "是否开启 AOF 持久化", "no", "生产建议 yes，避免重启丢数据", "高危");
        put(dict, "appendfsync", "AOF 刷盘策略", "everysec", "everysec 平衡性能与安全；always 最安全但最慢", "高危");
        put(dict, "save", "RDB 快照触发条件（秒 写次数，可多组）", "3600 1 300 100 60 10000", "生产保留默认；纯缓存可关闭", "高危");
        put(dict, "stop-writes-on-bgsave-error", "RDB 快照失败时停止写入", "yes", "保留 yes，防止持久化失效时继续写", "高危");
        put(dict, "requirepass", "旧版访问密码（Redis 6 前）", "", "Redis 6+ 改用 ACL 管理用户", "高危");
        put(dict, "timeout", "客户端空闲断开秒数", "0（不超时）", "建议 300，及时回收空闲连接", "普通");
        put(dict, "maxclients", "最大客户端连接数", "10000", "按并发估算，并预留系统文件描述符", "中危");
        put(dict, "tcp-keepalive", "TCP 保活探测间隔（秒）", "300", "保留默认", "普通");
        put(dict, "tcp-backlog", "TCP 连接队列长度", "511", "高并发可调大到 1024 以上", "普通");
        put(dict, "slowlog-log-slower-than", "慢查询阈值（微秒）", "10000", "按业务延迟要求设置，10000=10ms", "普通");
        put(dict, "slowlog-max-len", "慢日志最大条数", "128", "可调大到 1024，便于回溯", "普通");
        put(dict, "hash-max-listpack-entries", "hash 转紧凑编码的字段数阈值", "512", "保留默认", "中危");
        put(dict, "hash-max-listpack-value", "hash 字段值转紧凑编码的字节阈值", "64", "保留默认", "中危");
        put(dict, "list-max-listpack-size", "list 转紧凑编码的条目数阈值", "-2", "保留默认", "中危");
        put(dict, "set-max-intset-entries", "set 转整数集合的成员数阈值", "512", "保留默认", "中危");
        put(dict, "zset-max-listpack-entries", "zset 转紧凑编码的成员数阈值", "128", "保留默认", "中危");
        put(dict, "zset-max-listpack-value", "zset 成员值转紧凑编码的字节阈值", "64", "保留默认", "中危");
        put(dict, "repl-backlog-size", "主从复制积压缓冲大小", "1mb", "写量大时调大，如 64mb", "中危");
        put(dict, "repl-timeout", "复制超时秒数", "60", "保留默认", "普通");
        put(dict, "cluster-node-timeout", "集群节点超时毫秒数", "15000", "网络抖动时可适当调大", "中危");
        put(dict, "lazyfree-lazy-eviction", "淘汰时异步释放内存", "no", "大 Key 场景建议 yes，避免阻塞", "中危");
        put(dict, "lazyfree-lazy-expire", "过期时异步释放内存", "no", "大 Key 场景建议 yes", "中危");
        put(dict, "lazyfree-lazy-server-del", "DEL 异步释放内存", "no", "大 Key 场景建议 yes", "中危");
        put(dict, "activedefrag", "内存碎片自动整理", "no", "碎片率长期 >1.5 建议 yes", "中危");
        put(dict, "rdbcompression", "RDB 是否压缩", "yes", "保留 yes（省空间）", "普通");
        put(dict, "aof-use-rdb-preamble", "AOF 重写是否用 RDB 前导", "yes", "保留 yes（重写更快）", "普通");
        put(dict, "auto-aof-rewrite-percentage", "AOF 重写触发增长率", "100", "保留默认", "普通");
        put(dict, "auto-aof-rewrite-min-size", "AOF 重写最小触发大小", "64mb", "保留默认", "普通");
        put(dict, "loglevel", "日志级别", "notice", "排查期可临时 debug，稳定后改回 notice", "普通");
        put(dict, "databases", "逻辑数据库数量", "16", "运行中不可改", "只读");
        put(dict, "dir", "工作目录", "-", "运行中不可改（CONFIG REWRITE 可改）", "只读");
        return dict;
    }

    private static void put(Map<String, ConfigMeta> dict, String name, String desc, String def, String rec, String danger) {
        dict.put(name, new ConfigMeta(desc, def, rec, danger));
    }

    private static final class ConfigMeta {
        final String desc;
        final String defaultValue;
        final String recommend;
        final String danger;

        ConfigMeta(String desc, String defaultValue, String recommend, String danger) {
            this.desc = desc;
            this.defaultValue = defaultValue;
            this.recommend = recommend;
            this.danger = danger;
        }
    }

    @ModelField(id = true, list = true, show = true, readonly = true, search = true, add = true, update = false, name = {"参数名", "en:Parameter Name"}, info = {"Redis 配置参数名称", "en:Redis configuration parameter name"})
    public String paramName;

    @ModelField(list = true, show = true, update = true, add = true, input_type = InputType.textarea, name = {"参数值", "en:Parameter Value"}, info = {"Redis 配置参数值", "en:Redis configuration parameter value"})
    public String paramValue;

    @ModelField(show = true, readonly = true, add = false, update = false, name = {"只读", "en:Readonly"}, info = {"该配置是否为只读（不可修改）", "en:Whether this config is readonly"})
    public String readonly;

    @ModelField(show = true, readonly = true, add = false, update = false, name = {"参数说明", "en:Description"}, info = {"参数含义说明", "en:Parameter description"})
    public String paramDesc;

    @ModelField(show = true, readonly = true, add = false, update = false, name = {"默认值", "en:Default"}, info = {"参数默认值", "en:Default value"})
    public String defaultValue;

    @ModelField(show = true, readonly = true, add = false, update = false, name = {"生产建议", "en:Recommendation"}, info = {"生产环境建议值", "en:Production recommendation"})
    public String recommendation;

    @ModelField(show = true, readonly = true, add = false, update = false, name = {"危险等级", "en:Danger"}, info = {"修改该参数的风险等级", "en:Change risk level"})
    public String dangerLevel;

    @Override
    public java.util.List<String[]> page(int pageNum, int pageSize,
                                         Map<String, String> query, String[] listFields) throws Exception {
        Map<String, String> rawMap;
        if (getRedisUtil().isCluster()) {
            rawMap = getRedisUtil().executeOnFirstClusterNode(jedis -> jedis.configGet("*"));
        } else {
            rawMap = getRedisUtil().execute(jedis -> jedis.configGet("*"));
        }

        if (rawMap == null) return new ArrayList<>();

        java.util.List<String[]> allRows = new ArrayList<>();
        for (Map.Entry<String, String> entry : rawMap.entrySet()) {
            String name = entry.getKey();
            String val = entry.getValue();
            String searchKey = query != null ? query.get("paramName") : null;
            if (searchKey != null && !searchKey.isEmpty() && !name.toLowerCase().contains(searchKey.toLowerCase())) {
                continue;
            }
            allRows.add(new String[]{name, val});
        }

        int start = (pageNum - 1) * pageSize;
        if (start >= allRows.size()) return new ArrayList<>();
        int end = Math.min(start + pageSize, allRows.size());
        return allRows.subList(start, end);
    }

    @Override
    public int total(Map<String, String> query) {
        Map<String, String> rawMap;
        if (getRedisUtil().isCluster()) {
            rawMap = getRedisUtil().executeOnFirstClusterNode(jedis -> jedis.configGet("*"));
        } else {
            rawMap = getRedisUtil().execute(jedis -> jedis.configGet("*"));
        }

        if (rawMap == null) return 0;

        String searchKey = query != null ? query.get("paramName") : null;
        if (searchKey == null || searchKey.isEmpty()) {
            return rawMap.size();
        }

        int count = 0;
        for (String name : rawMap.keySet()) {
            if (name.toLowerCase().contains(searchKey.toLowerCase())) {
                count++;
            }
        }
        return count;
    }

    @Override
    public boolean contains(String id) {
        if (getRedisUtil().isCluster()) {
            return getRedisUtil().executeOnFirstClusterNode(jedis -> {
                Map<String, String> values = jedis.configGet(id);
                return values != null && !values.isEmpty();
            });
        }
        return getRedisUtil().execute(jedis -> {
            Map<String, String> values = jedis.configGet(id);
            return values != null && !values.isEmpty();
        });
    }

    @Override
    public Map<String, String> show(String id) {
        Map<String, String> rawMap;
        if (getRedisUtil().isCluster()) {
            rawMap = getRedisUtil().executeOnFirstClusterNode(jedis -> jedis.configGet(id));
        } else {
            rawMap = getRedisUtil().execute(jedis -> jedis.configGet(id));
        }

        Map<String, String> data = new LinkedHashMap<>();
        data.put("paramName", id);
        if (rawMap != null && rawMap.containsKey(id)) {
            data.put("paramValue", rawMap.get(id));
        } else {
            data.put("paramValue", "");
        }
        data.put("readonly", READONLY_CONFIGS.contains(id) ? "是" : "否");
        ConfigMeta meta = CONFIG_DICT.get(id);
        data.put("paramDesc", meta != null ? meta.desc : "（未收录，请参考 Redis 官方文档）");
        data.put("defaultValue", meta != null ? meta.defaultValue : "-");
        data.put("recommendation", meta != null ? meta.recommend : "-");
        data.put("dangerLevel", meta != null ? meta.danger : "普通");
        return data;
    }

    @Override
    public void update(String id, Map<String, String> data) throws Exception {
        String name = data.get("paramName");
        String value = data.get("paramValue");

        if (name == null || name.trim().isEmpty()) {
            throw new Exception("参数名不能为空");
        }
        if (value == null) {
            throw new Exception("参数值不能为空");
        }

        if (READONLY_CONFIGS.contains(name)) {
            throw new Exception("禁止修改只读配置: " + name);
        }

        executeConfigSet(name, value);
    }

    @Override
    public void add(Map<String, String> data) throws Exception {
        String name = data.get("paramName");
        String value = data.get("paramValue");

        if (name == null || name.trim().isEmpty()) {
            throw new Exception("参数名不能为空");
        }
        if (value == null || value.trim().isEmpty()) {
            throw new Exception("参数值不能为空");
        }

        if (READONLY_CONFIGS.contains(name)) {
            throw new Exception("禁止修改只读配置: " + name);
        }

        executeConfigSet(name, value);
    }

    private void executeConfigSet(String name, String value) throws Exception {
        if (getRedisUtil().isCluster()) {
            getRedisUtil().configSetOnAllNodes(name, value);
        } else {
            getRedisUtil().execute(jedis -> {
                String result = jedis.configSet(name, value);
                if (!"OK".equals(result)) {
                    throw new RuntimeException("CONFIG SET 失败: " + result);
                }
                return null;
            });
        }
    }

    @ModelAction(name = {"持久化配置", "en:Persist Config"}, list_head = true, roles = "operator",
            confirm = {"确认将当前运行配置写入配置文件（CONFIG REWRITE）？", "en:Persist runtime config to config file (CONFIG REWRITE)?"},
            info = {"把当前 CONFIG SET 的修改持久化到配置文件，重启后仍生效", "en:Persist runtime config changes to config file"})
    public void persistConfig(Request request) throws Exception {
        if (getRedisUtil().isCluster()) {
            throw new Exception("集群模式不支持 CONFIG REWRITE");
        }
        try {
            getRedisUtil().execute(jedis -> {
                jedis.configRewrite();
                return null;
            });
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            if (msg.contains("without a config file")) {
                throw new Exception("该 Redis 实例未使用配置文件启动，无法持久化配置；请改用 redis.conf 启动后重试");
            }
            throw e;
        }
    }

}
