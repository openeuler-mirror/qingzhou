package qingzhou.app.redis.service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import qingzhou.api.InputType;
import qingzhou.api.Request;
import qingzhou.api.action.Add;
import qingzhou.api.action.Delete;
import qingzhou.api.action.Page;
import qingzhou.api.action.Update;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelAction;
import qingzhou.api.annotations.ModelField;
import qingzhou.app.redis.RedisApp;
import qingzhou.app.redis.RedisModelBase;
import qingzhou.app.redis.store.ConfigTemplateStore;
import qingzhou.app.redis.store.model.ConfigTemplateEntry;

/**
 * 配置参数模板：把一组 CONFIG SET 参数保存为模板，一键应用到当前实例。
 * 模板仅存储参数文本，不直连 Redis；应用时逐项执行 CONFIG SET（集群下广播到各节点）。
 */
@Model(code = "configTemplate", icon = "Collection", menu = "redis-ops", order = 2, roles = "operator,admin",
        name = {"配置模板", "en:Config Template"},
        info = {"保存一组配置参数，一键应用到当前实例。", "en:Save a set of config parameters and apply them to the current instance."})
public class ConfigTemplate extends RedisModelBase implements Page, Add, Update, Delete {

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @ModelField(id = true, list = true, search = true, add = true, update = false,
            name = {"模板名称", "en:Template Name"}, info = {"模板名称，唯一", "en:Unique template name"})
    public String name;

    @ModelField(list = true, show = true, add = true, update = true, input_type = InputType.textarea,
            name = {"参数列表", "en:Parameters"},
            info = {"每行一条，格式：参数名=参数值，如 maxmemory=2gb", "en:One param per line, format: name=value"})
    public String params;

    @ModelField(list = true, show = true, add = true, update = true,
            name = {"备注", "en:Remark"}, info = {"模板用途说明", "en:Template usage note"})
    public String remark;

    @ModelField(list = true, show = true, readonly = true, add = false, update = false,
            name = {"更新时间", "en:Update Time"}, info = {"模板最后保存时间", "en:Last saved time"})
    public String updateTime;

    @Override
    public List<String[]> page(int pageNum, int pageSize, Map<String, String> query, String[] listFields) {
        List<ConfigTemplateEntry> all = new ArrayList<>(RedisApp.getConfigTemplateStore().getTemplates());
        String keyword = query != null ? query.get("name") : null;
        if (keyword != null && !keyword.isEmpty()) {
            all.removeIf(e -> !e.getId().toLowerCase().contains(keyword.toLowerCase()));
        }
        all.sort((a, b) -> Long.compare(b.getTimestamp(), a.getTimestamp()));
        int start = (pageNum - 1) * pageSize;
        if (start >= all.size()) return new ArrayList<>();
        int end = Math.min(start + pageSize, all.size());
        List<String[]> rows = new ArrayList<>();
        for (ConfigTemplateEntry entry : all.subList(start, end)) {
            rows.add(toArray(entry));
        }
        return rows;
    }

    @Override
    public int total(Map<String, String> query) {
        String keyword = query != null ? query.get("name") : null;
        if (keyword == null || keyword.isEmpty()) {
            return RedisApp.getConfigTemplateStore().getTemplates().size();
        }
        int count = 0;
        for (ConfigTemplateEntry entry : RedisApp.getConfigTemplateStore().getTemplates()) {
            if (entry.getId().toLowerCase().contains(keyword.toLowerCase())) {
                count++;
            }
        }
        return count;
    }

    @Override
    public boolean contains(String id) {
        return RedisApp.getConfigTemplateStore().get(id) != null;
    }

    @Override
    public void add(Map<String, String> data) throws Exception {
        String name = requireName(data.get("name"));
        if (RedisApp.getConfigTemplateStore().get(name) != null) {
            throw new Exception("模板已存在: " + name);
        }
        saveTemplate(name, data);
    }

    @Override
    public void update(String id, Map<String, String> data) throws Exception {
        if (RedisApp.getConfigTemplateStore().get(id) == null) {
            throw new Exception("模板不存在: " + id);
        }
        saveTemplate(id, data);
    }

    @Override
    public void delete(String id) throws Exception {
        if (!RedisApp.getConfigTemplateStore().delete(id)) {
            throw new Exception("模板不存在: " + id);
        }
    }

    private void saveTemplate(String name, Map<String, String> data) throws Exception {
        String params = data.get("params");
        if (params == null || params.trim().isEmpty()) {
            throw new Exception("参数列表不能为空");
        }
        List<String[]> pairs = parseParams(params);

        ConfigTemplateEntry entry = new ConfigTemplateEntry();
        entry.setId(name);
        entry.setParams(params.trim());
        entry.setRemark(data.get("remark"));
        entry.setTimestamp(System.currentTimeMillis());
        RedisApp.getConfigTemplateStore().save(entry);
    }

    private String requireName(String name) throws Exception {
        if (name == null || name.trim().isEmpty()) {
            throw new Exception("模板名称不能为空");
        }
        return name.trim();
    }

    /** 解析多行「参数名=参数值」，校验格式与只读参数。 */
    private List<String[]> parseParams(String params) throws Exception {
        List<String[]> pairs = new ArrayList<>();
        int lineNo = 0;
        for (String line : params.split("\\r?\\n")) {
            lineNo++;
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            int idx = trimmed.indexOf('=');
            if (idx <= 0 || idx == trimmed.length() - 1) {
                throw new Exception("第 " + lineNo + " 行格式错误，应为「参数名=参数值」: " + trimmed);
            }
            String paramName = trimmed.substring(0, idx).trim();
            String paramValue = trimmed.substring(idx + 1).trim();
            if (ServerConfig.READONLY_CONFIGS.contains(paramName)) {
                throw new Exception("第 " + lineNo + " 行包含运行中不可修改的只读参数: " + paramName);
            }
            pairs.add(new String[]{paramName, paramValue});
        }
        if (pairs.isEmpty()) {
            throw new Exception("参数列表中无有效参数");
        }
        return pairs;
    }

    @ModelAction(code = "apply", icon = "Promotion", name = {"应用模板", "en:Apply Template"},
            info = {"将模板中的参数逐项应用到当前实例（CONFIG SET）", "en:Apply all parameters in the template to the current instance"},
            roles = "operator,admin",
            confirm = {"确认将该模板的全部参数应用到当前实例？修改立即生效，请确认参数值无误", "en:Confirm applying this template to the current instance?"})
    public void apply(Request request) throws Exception {
        if (getRedisUtil() == null || !getRedisUtil().isConnected()) {
            throw new Exception("请先切换到一个 Redis 实例");
        }
        String id = request.getId();
        ConfigTemplateEntry entry = RedisApp.getConfigTemplateStore().get(id);
        if (entry == null) {
            throw new Exception("模板不存在: " + id);
        }
        List<String[]> pairs = parseParams(entry.getParams());

        List<String> failed = new ArrayList<>();
        for (String[] pair : pairs) {
            try {
                executeConfigSet(pair[0], pair[1]);
            } catch (Exception e) {
                failed.add(pair[0] + "=" + pair[1] + "（" + (e.getMessage() == null ? e.toString() : e.getMessage()) + "）");
            }
        }
        if (!failed.isEmpty()) {
            throw new Exception("模板「" + id + "」部分应用失败（成功 " + (pairs.size() - failed.size())
                    + " 项，失败 " + failed.size() + " 项）: " + String.join("; ", failed));
        }
        request.getResponse().success(true).message("模板「" + id + "」已应用，共 " + pairs.size() + " 项参数");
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

    private String[] toArray(ConfigTemplateEntry entry) {
        return new String[]{
                entry.getId(),
                entry.getParams(),
                entry.getRemark() == null ? "" : entry.getRemark(),
                formatTime(entry.getTimestamp()),
        };
    }

    private String formatTime(long millis) {
        return millis > 0 ? Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).format(TIME_FORMAT) : "-";
    }
}
