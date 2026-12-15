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
import qingzhou.app.redis.util.AsyncTaskExecutor;
import qingzhou.app.redis.util.RedisUtil;
import redis.clients.jedis.*;
import redis.clients.jedis.params.ScanParams;
import redis.clients.jedis.resps.ScanResult;

@Model(code = "keyBrowser", icon = "Search", menu = "redis-data", order = 1, roles = "operator,admin",
        name = {"Key 管理", "en:Key Browser"},
        info = {"浏览和管理 Redis Key 数据，支持新增、查看、修改、删除操作。",
                "en:Browse and manage Redis keys, supporting add, view, edit, and delete operations."})
@ModelAction(code = "delete", list = true, icon = "Delete", name = {"删除", "en:Delete"}, confirm = {"确认删除该 Key？此操作不可恢复", "en:Confirm deleting this key? This operation cannot be undone."}, roles = "admin")
public class KeyBrowser extends RedisModelBase implements Page, Add, Delete, Show, Update {

    private static final int MAX_SCAN_COUNT = 50000;
    private static final long SCAN_CACHE_TTL_MS = 30_000L;
    /** 扫描缓存条目上限：限制内存占用，超出按最久未使用淘汰（LRU 近似）。 */
    private static final int MAX_CACHE_ENTRIES = 3;
    private static final Map<String, ScanCache> scanCache = new java.util.concurrent.ConcurrentHashMap<>();

    @ModelField(id = true, add = true, list = true, show = true, search = true, update = false, required = true,
            name = {"Key 名称", "en:Key Name"},
            info = {"Redis 中存储的 Key 名称", "en:Key name stored in Redis"})
    public String key;

    @ModelField(add = true, list = true, update = false,
            input_type = InputType.select,
            options = {"string", "list", "set", "zset", "hash"},
            name = {"数据类型", "en:Type"},
            info = {"Key 的数据类型：string/list/set/zset/hash", "en:Data type of the key"})
    public String type = "string";

    @ModelField(add = true, input_type = InputType.textarea,
            name = {"值", "en:Value"},
            info = {"Key 的值内容。String 填写单值；List/Set 每行一个元素；Hash 每行 key:value；ZSet 每行 score:member",
                    "en:Value content. String: single value; List/Set: one per line; Hash: key:value; ZSet: score:member"})
    public String value;

    @ModelField(list = true, numeric = true,
            name = {"TTL（秒）", "en:TTL(sec)"},
            info = {"剩余存活时间（秒），-1 永不过期，-2 已过期；新增/编辑时输入0表示永不过期",
                    "en:Time to live in seconds, -1 no expiry; set 0 for no expiry when adding/editing"})
    public String ttl;

    @ModelField(list = true, show = true, readonly = true,
            name = {"大小", "en:Size"},
            info = {"String 为值的字节数(B)；List/Set/ZSet/Hash/Stream 为元素个数",
                    "en:Byte size for string; element count for collections"})
    public String size;

    @ModelField(show = true, readonly = true,
            name = {"内部编码", "en:Encoding"},
            info = {"Redis 内部使用的编码格式", "en:Internal encoding format used by Redis"})
    public String encoding;

    @ModelField(search = true, add = false, show = false, update = false,
            options = {"all", "string", "list", "set", "zset", "hash", "stream"},
            name = {"类型筛选", "en:Type Filter"},
            info = {"按数据类型筛选", "en:Filter by data type"})
    public String typeFilter;

    @ModelField(search = true, add = false, show = false, update = false,
            options = {"all", "active", "expired", "persistent"},
            name = {"过期筛选", "en:TTL Status"},
            info = {"按TTL状态筛选：active-有TTL, expired-已过期, persistent-永不过期",
                    "en:Filter by TTL status: active-has TTL, expired-expired, persistent-no expiry"})
    public String ttlFilter;

    @Override
    public java.util.List<String[]> page(int pageNum, int pageSize,
                                         Map<String, String> query, String[] listFields) {
        String rawPattern = query != null ? query.get("key") : null;
        final String pattern = (rawPattern == null || rawPattern.isEmpty()) ? "*" : "*" + rawPattern + "*";
        final String typeFilterVal = query != null ? query.get("typeFilter") : null;
        final String ttlFilterVal = query != null ? query.get("ttlFilter") : null;

        List<KeyInfo> infos = loadInfos(pattern);

        List<KeyInfo> filtered = new ArrayList<>();
        for (KeyInfo info : infos) {
            if (matchesTypeFilter(info.type, typeFilterVal) && matchesTtlFilter(info.ttl, ttlFilterVal)) {
                filtered.add(info);
            }
        }

        int start = (pageNum - 1) * pageSize;
        if (start >= filtered.size()) return new ArrayList<>();
        int end = Math.min(start + pageSize, filtered.size());
        List<KeyInfo> pageInfos = filtered.subList(start, end);

        fillSizes(pageInfos);

        java.util.List<String[]> rows = new ArrayList<>();
        for (KeyInfo info : pageInfos) {
            rows.add(new String[]{info.key, info.type, String.valueOf(info.ttl), formatSize(info.type, info.size)});
        }
        return rows;
    }

    /** 扫描并缓存 key 列表 + type/ttl，30s 内翻页复用，避免每次翻页重扫。 */
    private List<KeyInfo> loadInfos(String pattern) {
        String cacheKey = "infos:" + pattern;
        ScanCache cache = scanCache.get(cacheKey);
        if (cache != null && System.currentTimeMillis() - cache.timestamp < SCAN_CACHE_TTL_MS) {
            return cache.infos;
        }

        Set<String> allKeys = new LinkedHashSet<>();
        if (getRedisUtil().isCluster()) {
            int nodeCount = Math.max(1, getRedisUtil().executeWithCluster(JedisCluster::getClusterNodes).size());
            int perNodeLimit = Math.max(1000, MAX_SCAN_COUNT / nodeCount);
            final int limit = perNodeLimit;
            getRedisUtil().executeOnAllClusterNodes(jedis -> scanKeys(jedis, pattern, allKeys, limit));
        } else {
            getRedisUtil().execute(jedis -> {
                scanKeys(jedis, pattern, allKeys, MAX_SCAN_COUNT);
                return null;
            });
        }

        List<KeyInfo> infos = new ArrayList<>();
        String[] keyArray = allKeys.toArray(new String[0]);
        if (getRedisUtil().isCluster()) {
            getRedisUtil().executeWithCluster(jedisCluster -> {
                for (String k : keyArray) {
                    infos.add(new KeyInfo(k, jedisCluster.type(k), jedisCluster.ttl(k), 0));
                }
                return null;
            });
        } else {
            getRedisUtil().execute(jedis -> {
                Pipeline pipeline = jedis.pipelined();
                for (String k : keyArray) {
                    pipeline.type(k);
                    pipeline.ttl(k);
                }
                List<Object> results = pipeline.syncAndReturnAll();
                for (int i = 0; i < keyArray.length; i++) {
                    String t = String.valueOf(results.get(i * 2));
                    long ttlVal = (Long) results.get(i * 2 + 1);
                    infos.add(new KeyInfo(keyArray[i], t, ttlVal, 0));
                }
                return null;
            });
        }

        scanCache.put(cacheKey, new ScanCache(infos, System.currentTimeMillis()));
        cleanupScanCache();
        return infos;
    }

    /** 只对当前页的 key 查询 size。 */
    private void fillSizes(List<KeyInfo> pageInfos) {
        if (pageInfos.isEmpty()) return;
        if (getRedisUtil().isCluster()) {
            getRedisUtil().executeWithCluster(jedisCluster -> {
                for (KeyInfo info : pageInfos) {
                    info.size = getSizeByType(jedisCluster, info.key, info.type);
                }
                return null;
            });
        } else {
            getRedisUtil().execute(jedis -> {
                Pipeline sizePipeline = jedis.pipelined();
                for (KeyInfo info : pageInfos) {
                    switch (info.type) {
                        case "list": sizePipeline.llen(info.key); break;
                        case "set": sizePipeline.scard(info.key); break;
                        case "zset": sizePipeline.zcard(info.key); break;
                        case "hash": sizePipeline.hlen(info.key); break;
                        case "stream": sizePipeline.xlen(info.key); break;
                        default: sizePipeline.strlen(info.key); break;
                    }
                }
                List<Object> sizeResults = sizePipeline.syncAndReturnAll();
                for (int i = 0; i < pageInfos.size(); i++) {
                    KeyInfo info = pageInfos.get(i);
                    if ("none".equals(info.type)) continue;
                    Object sizeObj = sizeResults.get(i);
                    if (sizeObj instanceof Long) info.size = (Long) sizeObj;
                }
                return null;
            });
        }
    }

    private static class ScanCache {
        final List<KeyInfo> infos;
        final long timestamp;

        ScanCache(List<KeyInfo> infos, long timestamp) {
            this.infos = infos;
            this.timestamp = timestamp;
        }
    }

    private void cleanupScanCache() {
        long now = System.currentTimeMillis();
        // 先清过期（TTL×3 视为过期，避免正在翻页的缓存被立即淘汰）
        scanCache.entrySet().removeIf(e -> now - e.getValue().timestamp > SCAN_CACHE_TTL_MS * 3);
        // 再按容量上限淘汰最久未更新的条目，防止多个 pattern 同时缓存把内存顶高
        while (scanCache.size() > MAX_CACHE_ENTRIES) {
            String oldestKey = null;
            long oldestTime = Long.MAX_VALUE;
            for (Map.Entry<String, ScanCache> entry : scanCache.entrySet()) {
                if (entry.getValue().timestamp < oldestTime) {
                    oldestTime = entry.getValue().timestamp;
                    oldestKey = entry.getKey();
                }
            }
            if (oldestKey == null) {
                break;
            }
            scanCache.remove(oldestKey);
        }
    }

    /** 写操作后使扫描缓存失效，避免删除/新增/编辑后列表仍显示旧数据。 */
    private static void invalidateScanCache() {
        scanCache.clear();
    }

    private static class KeyInfo {
        final String key;
        final String type;
        final long ttl;
        long size;

        KeyInfo(String key, String type, long ttl, long size) {
            this.key = key;
            this.type = type;
            this.ttl = ttl;
            this.size = size;
        }
    }

    private static String formatSize(String type, long size) {
        return "string".equals(type) ? size + " B" : size + " 个";
    }

    private boolean matchesTypeFilter(String actualType, String typeFilter) {
        if (typeFilter == null || typeFilter.isEmpty() || "all".equals(typeFilter)) return true;
        return typeFilter.equals(actualType);
    }

    private boolean matchesTtlFilter(long ttl, String ttlFilter) {
        if (ttlFilter == null || ttlFilter.isEmpty() || "all".equals(ttlFilter)) return true;
        switch (ttlFilter) {
            case "active":
                return ttl > 0;
            case "expired":
                return ttl == -2;
            case "persistent":
                return ttl == -1;
            default:
                return true;
        }
    }

    private long getSizeByType(JedisCluster jedisCluster, String key, String type) {
        switch (type) {
            case "list":
                return jedisCluster.llen(key);
            case "set":
                return jedisCluster.scard(key);
            case "zset":
                return jedisCluster.zcard(key);
            case "hash":
                return jedisCluster.hlen(key);
            case "stream":
                return jedisCluster.xlen(key);
            default:
                return 0;
        }
    }

    private void scanKeys(Jedis jedis, String pattern, Set<String> collector, int maxCount) {
        String cursor = ScanParams.SCAN_POINTER_START;
        ScanParams params = new ScanParams().match(pattern).count(500);
        int scanned = 0;
        do {
            ScanResult<String> result = jedis.scan(cursor, params);
            collector.addAll(result.getResult());
            cursor = result.getCursor();
            scanned += result.getResult().size();
            if (scanned >= maxCount) break;
        } while (!cursor.equals(ScanParams.SCAN_POINTER_START));
    }

    @Override
    public int total(Map<String, String> query) {
        String rawPattern = query != null ? query.get("key") : null;
        final String pattern = (rawPattern == null || rawPattern.isEmpty()) ? "*" : "*" + rawPattern + "*";
        final String typeFilterVal = query != null ? query.get("typeFilter") : null;
        final String ttlFilterVal = query != null ? query.get("ttlFilter") : null;

        List<KeyInfo> infos = loadInfos(pattern);
        int count = 0;
        for (KeyInfo info : infos) {
            if (matchesTypeFilter(info.type, typeFilterVal) && matchesTtlFilter(info.ttl, ttlFilterVal)) {
                count++;
            }
        }
        return count;
    }

    @Override
    public boolean contains(String id) {
        if (getRedisUtil().isCluster()) {
            return getRedisUtil().executeWithCluster(jedisCluster -> jedisCluster.exists(id));
        }
        return getRedisUtil().execute(jedis -> jedis.exists(id));
    }

    @Override
    public void add(Map<String, String> data) throws Exception {
        String k = data.get("key");
        if (k == null || k.trim().isEmpty()) {
            throw new Exception("Key 名称不能为空");
        }
        final String typeVal = data.getOrDefault("type", "string");
        final String v = data.get("value");
        String ttlStr = data.get("ttl");
        final int ttlSec = (ttlStr != null && !ttlStr.isEmpty()) ? Integer.parseInt(ttlStr) : 0;

        if (getRedisUtil().isCluster()) {
            if (getRedisUtil().executeWithCluster(jedisCluster -> jedisCluster.exists(k))) {
                throw new Exception("Key 已存在：" + k);
            }
        } else {
            if (getRedisUtil().execute(jedis -> jedis.exists(k))) {
                throw new Exception("Key 已存在：" + k);
            }
        }

        if (getRedisUtil().isCluster()) {
            getRedisUtil().executeWithCluster(jedisCluster -> {
                addKey(jedisCluster, k, typeVal, v, ttlSec);
                return null;
            });
        } else {
            getRedisUtil().execute(jedis -> {
                addKeyStandalone(jedis, k, typeVal, v, ttlSec);
                return null;
            });
        }
        invalidateScanCache();
    }

    private void addKeyStandalone(Jedis jedis, String k, String typeVal, String v, int ttlSec) {
        switch (typeVal) {
            case "string":
                if (ttlSec > 0) jedis.setex(k, ttlSec, v != null ? v : "");
                else jedis.set(k, v != null ? v : "");
                break;
            case "list":
                if (v != null && !v.isEmpty()) {
                    for (String item : v.split("\n")) {
                        if (!item.trim().isEmpty()) jedis.rpush(k, item.trim());
                    }
                }
                if (ttlSec > 0) jedis.expire(k, ttlSec);
                break;
            case "set":
                if (v != null && !v.isEmpty()) {
                    for (String item : v.split("\n")) {
                        if (!item.trim().isEmpty()) jedis.sadd(k, item.trim());
                    }
                }
                if (ttlSec > 0) jedis.expire(k, ttlSec);
                break;
            case "zset":
                if (v != null && !v.isEmpty()) {
                    for (String item : v.split("\n")) {
                        if (item.trim().isEmpty()) continue;
                        int colonIdx = item.indexOf(':');
                        if (colonIdx > 0) {
                            double score = Double.parseDouble(item.substring(0, colonIdx).trim());
                            String member = item.substring(colonIdx + 1).trim();
                            jedis.zadd(k, score, member);
                        }
                    }
                }
                if (ttlSec > 0) jedis.expire(k, ttlSec);
                break;
            case "hash":
                if (v != null && !v.isEmpty()) {
                    for (String item : v.split("\n")) {
                        if (item.trim().isEmpty()) continue;
                        int colonIdx = item.indexOf(':');
                        if (colonIdx > 0) {
                            String field = item.substring(0, colonIdx).trim();
                            String fieldVal = item.substring(colonIdx + 1).trim();
                            jedis.hset(k, field, fieldVal);
                        }
                    }
                }
                if (ttlSec > 0) jedis.expire(k, ttlSec);
                break;
            default:
                if (ttlSec > 0) jedis.setex(k, ttlSec, v != null ? v : "");
                else jedis.set(k, v != null ? v : "");
        }
    }

    private void addKey(JedisCluster jedisCluster, String k, String typeVal, String v, int ttlSec) {
        switch (typeVal) {
            case "string":
                if (ttlSec > 0) jedisCluster.setex(k, ttlSec, v != null ? v : "");
                else jedisCluster.set(k, v != null ? v : "");
                break;
            case "list":
                if (v != null && !v.isEmpty()) {
                    for (String item : v.split("\n")) {
                        if (!item.trim().isEmpty()) jedisCluster.rpush(k, item.trim());
                    }
                }
                if (ttlSec > 0) jedisCluster.expire(k, ttlSec);
                break;
            case "set":
                if (v != null && !v.isEmpty()) {
                    for (String item : v.split("\n")) {
                        if (!item.trim().isEmpty()) jedisCluster.sadd(k, item.trim());
                    }
                }
                if (ttlSec > 0) jedisCluster.expire(k, ttlSec);
                break;
            case "zset":
                if (v != null && !v.isEmpty()) {
                    for (String item : v.split("\n")) {
                        if (item.trim().isEmpty()) continue;
                        int colonIdx = item.indexOf(':');
                        if (colonIdx > 0) {
                            double score = Double.parseDouble(item.substring(0, colonIdx).trim());
                            String member = item.substring(colonIdx + 1).trim();
                            jedisCluster.zadd(k, score, member);
                        }
                    }
                }
                if (ttlSec > 0) jedisCluster.expire(k, ttlSec);
                break;
            case "hash":
                if (v != null && !v.isEmpty()) {
                    for (String item : v.split("\n")) {
                        if (item.trim().isEmpty()) continue;
                        int colonIdx = item.indexOf(':');
                        if (colonIdx > 0) {
                            String field = item.substring(0, colonIdx).trim();
                            String fieldVal = item.substring(colonIdx + 1).trim();
                            jedisCluster.hset(k, field, fieldVal);
                        }
                    }
                }
                if (ttlSec > 0) jedisCluster.expire(k, ttlSec);
                break;
            default:
                if (ttlSec > 0) jedisCluster.setex(k, ttlSec, v != null ? v : "");
                else jedisCluster.set(k, v != null ? v : "");
        }
    }


    @Override
    public Map<String, String> show(String id) {
        if (getRedisUtil().isCluster()) {
            return getRedisUtil().executeWithCluster(jedisCluster -> showKey(jedisCluster, id));
        }
        return getRedisUtil().execute(jedis -> showKeyStandalone(jedis, id));
    }

    private Map<String, String> showKeyStandalone(Jedis jedis, String id) {
        Map<String, String> data = new LinkedHashMap<>();
        String t = jedis.type(id);
        long ttlVal = jedis.ttl(id);
        String enc = jedis.objectEncoding(id);
        data.put("key", id);
        data.put("type", t);
        data.put("ttl", String.valueOf(ttlVal));
        data.put("encoding", enc != null ? enc : "-");
        fillValue(data, jedis, id, t);
        return data;
    }

    private Map<String, String> showKey(JedisCluster jedisCluster, String id) {
        Map<String, String> data = new LinkedHashMap<>();
        String t = jedisCluster.type(id);
        long ttlVal = jedisCluster.ttl(id);
        data.put("key", id);
        data.put("type", t);
        data.put("ttl", String.valueOf(ttlVal));
        data.put("encoding", "-");
        fillValueCluster(data, jedisCluster, id, t);
        return data;
    }

    private void fillValue(Map<String, String> data, Jedis jedis, String id, String t) {
        StringBuilder valueStr = new StringBuilder();
        switch (t) {
            case "string":
                data.put("size", formatSize("string", jedis.strlen(id)));
                valueStr.append(jedis.get(id));
                break;
            case "list": {
                long len = jedis.llen(id);
                data.put("size", formatSize(t, len));
                List<String> items = jedis.lrange(id, 0, 99);
                if (items != null) {
                    for (String item : items) {
                        valueStr.append(item).append("\n");
                    }
                }
                if (len > 100) valueStr.append("...(截断，共").append(len).append("条)");
                break;
            }
            case "set": {
                long len = jedis.scard(id);
                data.put("size", formatSize(t, len));
                ScanResult<String> scan = jedis.sscan(id, ScanParams.SCAN_POINTER_START, new ScanParams().count(100));
                int idx = 0;
                if (scan != null && scan.getResult() != null) {
                    for (String m : scan.getResult()) {
                        if (idx++ >= 100) break;
                        valueStr.append(m).append("\n");
                    }
                }
                if (len > 100) valueStr.append("...(截断，共").append(len).append("条)");
                break;
            }
            case "zset": {
                long len = jedis.zcard(id);
                data.put("size", formatSize(t, len));
                java.util.List<redis.clients.jedis.resps.Tuple> tuples = jedis.zrangeWithScores(id, 0, 99);
                int idx = 0;
                if (tuples != null) {
                    for (redis.clients.jedis.resps.Tuple tuple : tuples) {
                        if (idx++ >= 100) break;
                        valueStr.append(tuple.getScore()).append(":").append(tuple.getElement()).append("\n");
                    }
                }
                if (len > 100) valueStr.append("...(截断，共").append(len).append("条)");
                break;
            }
            case "hash": {
                long len = jedis.hlen(id);
                data.put("size", formatSize(t, len));
                ScanResult<Map.Entry<String, String>> scan = jedis.hscan(id, ScanParams.SCAN_POINTER_START, new ScanParams().count(100));
                int count = 0;
                if (scan != null && scan.getResult() != null) {
                    for (Map.Entry<String, String> e : scan.getResult()) {
                        if (count++ >= 100) break;
                        valueStr.append(e.getKey()).append(":").append(e.getValue()).append("\n");
                    }
                }
                if (len > 100) valueStr.append("...(截断，共").append(len).append("条)");
                break;
            }
            case "stream": {
                long len = jedis.xlen(id);
                data.put("size", formatSize(t, len));
                valueStr.append("Stream length: ").append(len);
                break;
            }
            default:
                valueStr.append("Unsupported type: ").append(t);
        }
        data.put("value", valueStr.toString());
    }

    private void fillValueCluster(Map<String, String> data, JedisCluster jedisCluster, String id, String t) {
        StringBuilder valueStr = new StringBuilder();
        switch (t) {
            case "string":
                data.put("size", formatSize("string", jedisCluster.strlen(id)));
                valueStr.append(jedisCluster.get(id));
                break;
            case "list": {
                long len = jedisCluster.llen(id);
                data.put("size", formatSize(t, len));
                List<String> items = jedisCluster.lrange(id, 0, 99);
                if (items != null) {
                    for (String item : items) {
                        valueStr.append(item).append("\n");
                    }
                }
                if (len > 100) valueStr.append("...(截断，共").append(len).append("条)");
                break;
            }
            case "set": {
                long len = jedisCluster.scard(id);
                data.put("size", formatSize(t, len));
                ScanResult<String> scan = jedisCluster.sscan(id, ScanParams.SCAN_POINTER_START, new ScanParams().count(100));
                int idx = 0;
                if (scan != null && scan.getResult() != null) {
                    for (String m : scan.getResult()) {
                        if (idx++ >= 100) break;
                        valueStr.append(m).append("\n");
                    }
                }
                if (len > 100) valueStr.append("...(截断，共").append(len).append("条)");
                break;
            }
            case "zset": {
                long len = jedisCluster.zcard(id);
                data.put("size", formatSize(t, len));
                java.util.List<redis.clients.jedis.resps.Tuple> tuples = jedisCluster.zrangeWithScores(id, 0, 99);
                int idx = 0;
                if (tuples != null) {
                    for (redis.clients.jedis.resps.Tuple tuple : tuples) {
                        if (idx++ >= 100) break;
                        valueStr.append(tuple.getScore()).append(":").append(tuple.getElement()).append("\n");
                    }
                }
                if (len > 100) valueStr.append("...(截断，共").append(len).append("条)");
                break;
            }
            case "hash": {
                long len = jedisCluster.hlen(id);
                data.put("size", formatSize(t, len));
                ScanResult<Map.Entry<String, String>> scan = jedisCluster.hscan(id, ScanParams.SCAN_POINTER_START, new ScanParams().count(100));
                int count = 0;
                if (scan != null && scan.getResult() != null) {
                    for (Map.Entry<String, String> e : scan.getResult()) {
                        if (count++ >= 100) break;
                        valueStr.append(e.getKey()).append(":").append(e.getValue()).append("\n");
                    }
                }
                if (len > 100) valueStr.append("...(截断，共").append(len).append("条)");
                break;
            }
            case "stream": {
                long len = jedisCluster.xlen(id);
                data.put("size", formatSize(t, len));
                valueStr.append("Stream length: ").append(len);
                break;
            }
            default:
                valueStr.append("Unsupported type: ").append(t);
        }
        data.put("value", valueStr.toString());
    }

    @Override
    public void update(String id, Map<String, String> data) {
        String v = data.get("value");
        String ttlStr = data.get("ttl");
        String currentType = getType(id);

        // 先校验输入，避免 Lua 执行失败导致已删除的 Key 无法恢复
        validateValue(currentType, v);

        long ttl;
        if (ttlStr == null || ttlStr.isEmpty()) {
            ttl = getTtl(id);
        } else {
            ttl = Long.parseLong(ttlStr);
        }

        String typeArg = currentType != null ? currentType : "string";
        String valueArg = v != null ? v : "";
        List<String> keys = Collections.singletonList(id);
        List<String> args = Arrays.asList(typeArg, String.valueOf(ttl), valueArg);

        if (getRedisUtil().isCluster()) {
            getRedisUtil().executeWithCluster(jedisCluster -> {
                jedisCluster.eval(UPDATE_SCRIPT, keys, args);
                return null;
            });
        } else {
            getRedisUtil().execute(jedis -> {
                jedis.eval(UPDATE_SCRIPT, keys, args);
                return null;
            });
        }
        invalidateScanCache();
    }

    private String getType(String key) {
        if (getRedisUtil().isCluster()) {
            return getRedisUtil().executeWithCluster(jedisCluster -> jedisCluster.type(key));
        }
        return getRedisUtil().execute(jedis -> jedis.type(key));
    }

    private long getTtl(String key) {
        if (getRedisUtil().isCluster()) {
            Long ttl = getRedisUtil().executeWithCluster(jedisCluster -> jedisCluster.ttl(key));
            return ttl != null ? ttl : -1;
        }
        Long ttl = getRedisUtil().execute(jedis -> jedis.ttl(key));
        return ttl != null ? ttl : -1;
    }

    private void validateValue(String type, String value) {
        if (value == null || value.isEmpty()) {
            return;
        }
        if ("zset".equals(type)) {
            for (String item : value.split("\n")) {
                if (item.trim().isEmpty()) {
                    continue;
                }
                int colon = item.indexOf(':');
                if (colon <= 0) {
                    throw new RuntimeException("ZSet 行格式错误（应为 score:member）: " + item);
                }
                try {
                    Double.parseDouble(item.substring(0, colon).trim());
                } catch (NumberFormatException e) {
                    throw new RuntimeException("ZSet score 无效: " + item.substring(0, colon).trim());
                }
            }
        } else if ("hash".equals(type)) {
            for (String item : value.split("\n")) {
                if (item.trim().isEmpty()) {
                    continue;
                }
                if (item.indexOf(':') <= 0) {
                    throw new RuntimeException("Hash 行格式错误（应为 field:value）: " + item);
                }
            }
        }
    }

    private static final String UPDATE_SCRIPT =
            "local key = KEYS[1] " +
            "redis.call('DEL', key) " +
            "local t = ARGV[1] " +
            "local ttl = tonumber(ARGV[2]) " +
            "local value = ARGV[3] " +
            "if t == 'string' then redis.call('SET', key, value) " +
            "elseif t == 'list' then for line in string.gmatch(value, \"[^\\n]+\") do redis.call('RPUSH', key, line) end " +
            "elseif t == 'set' then for line in string.gmatch(value, \"[^\\n]+\") do redis.call('SADD', key, line) end " +
            "elseif t == 'zset' then for line in string.gmatch(value, \"[^\\n]+\") do local colon = string.find(line, ':') if colon then redis.call('ZADD', key, string.sub(line, 1, colon - 1), string.sub(line, colon + 1)) end end " +
            "elseif t == 'hash' then for line in string.gmatch(value, \"[^\\n]+\") do local colon = string.find(line, ':') if colon then redis.call('HSET', key, string.sub(line, 1, colon - 1), string.sub(line, colon + 1)) end end " +
            "end " +
            "if ttl and ttl > 0 then redis.call('EXPIRE', key, ttl) elseif ttl and ttl == -1 then redis.call('PERSIST', key) end " +
            "return 1";

    @Override
    public void delete(String id) throws Exception {
        if (getRedisUtil().isCluster()) {
            getRedisUtil().executeWithCluster(jedisCluster -> jedisCluster.del(id));
        } else {
            getRedisUtil().execute(jedis -> jedis.del(id));
        }
        invalidateScanCache();
    }

    @ModelAction(name = {"批量删除", "en:Batch Delete"},
            info = {"按当前筛选条件批量删除匹配的 Key，操作不可恢复", "en:Batch delete keys matching current filters (irreversible)"},
            list_head = true, roles = "admin")
    public void batchDelete(Request request) throws Exception {
        final String rawPattern = request.getParameter("key");
        final String pattern = (rawPattern == null || rawPattern.isEmpty()) ? "*" : "*" + rawPattern + "*";
        final String typeFilter = request.getParameter("typeFilter");
        final String ttlFilter = request.getParameter("ttlFilter");
        final RedisUtil util = getRedisUtil();
        final String instanceName = RedisApp.getCurrentInstanceName();

        String taskId = AsyncTaskExecutor.submit(RedisApp.getAsyncTaskStore(), "批量删除 Key", "Key 管理", instanceName, progress -> {
            List<String> targets = collectMatchingKeys(util, pattern, typeFilter, ttlFilter);
            int total = targets.size();
            if (total == 0) {
                progress.update("无匹配 Key");
                return;
            }
            int done = 0;
            List<String> batch = new ArrayList<>();
            for (String key : targets) {
                batch.add(key);
                if (batch.size() >= 500) {
                    done += deleteBatch(util, batch);
                    batch.clear();
                    progress.update("已删除 " + done + " / " + total);
                }
            }
            if (!batch.isEmpty()) {
                done += deleteBatch(util, batch);
            }
            progress.update("已删除 " + done + " / " + total);
            invalidateScanCache();
        });
        request.getResponse().success(true).message("批量删除任务已提交").data(taskId);
    }

    private List<String> collectMatchingKeys(RedisUtil util, String pattern, String typeFilter, String ttlFilter) {
        Set<String> keySet = new LinkedHashSet<>();
        if (util.isCluster()) {
            int nodeCount = Math.max(1, util.executeWithCluster(JedisCluster::getClusterNodes).size());
            int perNodeLimit = Math.max(1000, MAX_SCAN_COUNT / nodeCount);
            final int limit = perNodeLimit;
            util.executeOnAllMastersOrThrow(jedis -> scanKeys(jedis, pattern, keySet, limit));
        } else {
            util.execute(jedis -> {
                scanKeys(jedis, pattern, keySet, MAX_SCAN_COUNT);
                return null;
            });
        }

        List<String> allKeys = new ArrayList<>(keySet);
        List<String> targets = new ArrayList<>();
        if (util.isCluster()) {
            util.executeWithCluster(jedisCluster -> {
                for (String key : allKeys) {
                    String type = jedisCluster.type(key);
                    long ttl = jedisCluster.ttl(key);
                    if (matchesTypeFilter(type, typeFilter) && matchesTtlFilter(ttl, ttlFilter)) {
                        targets.add(key);
                    }
                }
                return null;
            });
        } else {
            util.execute(jedis -> {
                Pipeline pipeline = jedis.pipelined();
                for (String key : allKeys) {
                    pipeline.type(key);
                    pipeline.ttl(key);
                }
                List<Object> results = pipeline.syncAndReturnAll();
                for (int i = 0; i < allKeys.size(); i++) {
                    String type = String.valueOf(results.get(i * 2));
                    long ttl = (Long) results.get(i * 2 + 1);
                    if (matchesTypeFilter(type, typeFilter) && matchesTtlFilter(ttl, ttlFilter)) {
                        targets.add(allKeys.get(i));
                    }
                }
                return null;
            });
        }
        return targets;
    }

    private int deleteBatch(RedisUtil util, List<String> keys) {
        if (keys.isEmpty()) return 0;
        if (util.isCluster()) {
            Integer deleted = util.executeWithCluster(jedisCluster -> {
                int count = 0;
                for (String key : keys) {
                    count += jedisCluster.del(key);
                }
                return count;
            });
            return deleted != null ? deleted : 0;
        }
        Long deleted = util.execute(jedis -> jedis.del(keys.toArray(new String[0])));
        return deleted != null ? deleted.intValue() : 0;
    }
}
