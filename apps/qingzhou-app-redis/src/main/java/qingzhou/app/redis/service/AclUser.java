package qingzhou.app.redis.service;

import java.util.*;

import qingzhou.api.InputType;
import qingzhou.api.action.Add;
import qingzhou.api.action.Delete;
import qingzhou.api.action.Page;
import qingzhou.api.action.Show;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;
import qingzhou.app.redis.RedisModelBase;
import qingzhou.app.redis.util.CapabilityUtil;
import redis.clients.jedis.Jedis;

@Model(code = "aclUser", icon = "UserFilled", menu = "redis-security", order = 1, roles = "admin",
        name = {"ACL 用户", "en:ACL Users"},
        info = {"管理 Redis ACL 用户（需 Redis 6.0+）；支持创建与删除用户，权限规则由命令参数决定。",
                "en:Manage Redis ACL users (Redis 6.0+); create and delete users."})
public class AclUser extends RedisModelBase implements Page, Show, Add, Delete {

    @ModelField(id = true, list = true, show = true, readonly = true, add = false, name = {"用户名", "en:Username"},
            info = {"ACL 用户名", "en:ACL username"})
    public String id;

    @ModelField(list = true, show = true, add = true, readonly = false,
            options = {"on", "off"}, color = {"on:#67C23A", "off:#909399"},
            name = {"状态", "en:Status"}, info = {"用户启用 / 禁用", "en:on / off"})
    public String flags;

    @ModelField(show = true, readonly = true, input_type = InputType.textarea, name = {"命令权限", "en:Commands"},
            info = {"允许 / 禁用的命令规则", "en:Allowed / denied command rules"})
    public String commands;

    @ModelField(show = true, readonly = true, input_type = InputType.textarea, name = {"Key 权限", "en:Key Patterns"},
            info = {"允许访问的键模式", "en:Accessible key patterns"})
    public String keys;

    @ModelField(show = true, readonly = true, input_type = InputType.textarea, name = {"频道权限", "en:Channel Patterns"},
            info = {"允许访问的 Pub/Sub 频道模式", "en:Accessible channel patterns"})
    public String channels;

    @ModelField(add = true, required = true, name = {"新用户名", "en:New Username"},
            info = {"创建时填写的用户名", "en:Username to create"})
    public String username;

    @ModelField(add = true, input_type = InputType.password, name = {"密码", "en:Password"},
            info = {"创建时设置的密码；留空表示无密码（nopass）", "en:Password; leave blank for nopass"})
    public String password;

    @Override
    public List<String[]> page(int pageNum, int pageSize, Map<String, String> query, String[] listFields) throws Exception {
        CapabilityUtil.requireAcl("ACL 用户管理");
        List<Map<String, String>> rows = new ArrayList<>();
        for (String line : aclList()) {
            Map<String, String> row = parseAclLine(line);
            if (row != null) rows.add(row);
        }
        return paginate(rows, pageNum, pageSize, listFields);
    }

    @Override
    public int total(Map<String, String> query) {
        CapabilityUtil.requireAcl("ACL 用户管理");
        return aclList().size();
    }

    @Override
    public boolean contains(String id) {
        for (String line : aclList()) {
            Map<String, String> row = parseAclLine(line);
            if (row != null && id.equals(row.get("id"))) return true;
        }
        return false;
    }

    @Override
    public Map<String, String> show(String id) throws Exception {
        CapabilityUtil.requireAcl("ACL 用户管理");
        for (String line : aclList()) {
            Map<String, String> row = parseAclLine(line);
            if (row != null && id.equals(row.get("id"))) return row;
        }
        throw new Exception("用户不存在: " + id);
    }

    @Override
    public void add(Map<String, String> data) throws Exception {
        CapabilityUtil.requireAcl("ACL 用户管理");
        String name = data.get("username");
        if (name == null || name.trim().isEmpty()) {
            throw new Exception("用户名不能为空");
        }
        name = name.trim();
        List<String> params = new ArrayList<>();
        params.add(name);
        params.add("off".equals(data.get("flags")) ? "off" : "on");
        String password = data.get("password");
        if (password != null && !password.isEmpty()) {
            params.add(">" + password);
        } else {
            params.add("nopass");
        }
        final String userName = name;
        String result = getRedisUtil().execute(jedis -> jedis.aclSetUser(userName, params.toArray(new String[0])));
        if (result == null || !"OK".equalsIgnoreCase(result)) {
            throw new Exception("创建 ACL 用户失败");
        }
    }

    @Override
    public void delete(String id) throws Exception {
        CapabilityUtil.requireAcl("ACL 用户管理");
        Long removed = getRedisUtil().execute(jedis -> jedis.aclDelUser(id));
        if (removed == null || removed <= 0) {
            throw new Exception("删除 ACL 用户失败，用户可能不存在: " + id);
        }
    }

    private List<String> aclList() {
        return getRedisUtil().execute(Jedis::aclList);
    }

    /** 解析 ACL LIST 单行：user <name> on|off [nopass|#hash|>pass] [~pat] [&pat] [+cmd|-cmd]... */
    private Map<String, String> parseAclLine(String line) {
        String[] parts = line.trim().split("\\s+");
        if (parts.length < 3 || !"user".equals(parts[0])) return null;
        Map<String, String> row = new LinkedHashMap<>();
        row.put("id", parts[1]);
        row.put("flags", "off".equals(parts[2]) ? "off" : "on");
        StringBuilder cmds = new StringBuilder();
        StringBuilder keys = new StringBuilder();
        StringBuilder channels = new StringBuilder();
        for (int i = 3; i < parts.length; i++) {
            String p = parts[i];
            if (p.startsWith("+") || p.startsWith("-")) {
                if (cmds.length() > 0) cmds.append('\n');
                cmds.append(p);
            } else if (p.startsWith("~")) {
                if (keys.length() > 0) keys.append('\n');
                keys.append(p);
            } else if (p.startsWith("&")) {
                if (channels.length() > 0) channels.append('\n');
                channels.append(p);
            }
        }
        row.put("commands", cmds.toString());
        row.put("keys", keys.toString());
        row.put("channels", channels.toString());
        return row;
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
