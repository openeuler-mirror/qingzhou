package qingzhou.app.redis.service;

import java.util.*;

import qingzhou.api.InputType;
import qingzhou.api.action.Add;
import qingzhou.api.action.Delete;
import qingzhou.api.action.Page;
import qingzhou.api.action.Show;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelField;
import qingzhou.app.redis.RedisApp;
import qingzhou.app.redis.RedisModelBase;

@Model(code = "redisCredential", icon = "Lock", menu = "redis-security", order = 2, roles = "admin",
        name = {"凭据管理", "en:Credentials"},
        info = {"为探测到但无法自动读取密码的实例补填连接凭据；保存后立即重新探测。",
                "en:Fill in connection credentials for detected instances; re-probe immediately after save."})
public class RedisCredential extends RedisModelBase implements Page, Show, Add, Delete {

    @ModelField(id = true, list = true, show = true, readonly = true, add = false, name = {"凭据 ID", "en:Credential ID"},
            info = {"凭据唯一标识", "en:Unique credential ID"})
    public String id;

    @ModelField(list = true, show = true, add = true, required = true, host = true, name = {"主机地址", "en:Host"},
            info = {"Redis 监听地址", "en:Redis listen host"})
    public String host;

    @ModelField(list = true, show = true, add = true, required = true, numeric = true, port = true, name = {"端口", "en:Port"},
            info = {"Redis 监听端口", "en:Redis listen port"})
    public String port;

    @ModelField(add = true, required = true, input_type = InputType.password, name = {"密码", "en:Password"},
            info = {"连接密码（保存后不回显）", "en:Connection password (not echoed after save)"})
    public String password;

    @Override
    public List<String[]> page(int pageNum, int pageSize, Map<String, String> query, String[] listFields) {
        List<Map<String, String>> rows = new ArrayList<>();
        for (String key : RedisApp.getCredentials().keySet()) {
            String[] hp = split(key);
            if (hp == null) continue;
            Map<String, String> row = new LinkedHashMap<>();
            row.put("id", RedisApp.credentialId(hp[0], Integer.parseInt(hp[1])));
            row.put("host", hp[0]);
            row.put("port", hp[1]);
            rows.add(row);
        }
        return paginate(rows, pageNum, pageSize, listFields);
    }

    @Override
    public int total(Map<String, String> query) {
        return RedisApp.getCredentials().size();
    }

    @Override
    public boolean contains(String id) {
        return RedisApp.credentialKeyById(id) != null;
    }

    @Override
    public Map<String, String> show(String id) throws Exception {
        String key = RedisApp.credentialKeyById(id);
        if (key == null) throw new Exception("凭据不存在: " + id);
        String[] hp = split(key);
        Map<String, String> data = new LinkedHashMap<>();
        data.put("id", id);
        data.put("host", hp[0]);
        data.put("port", hp[1]);
        return data;
    }

    @Override
    public void add(Map<String, String> data) throws Exception {
        String host = data.get("host");
        String port = data.get("port");
        String password = data.get("password");
        int p = Integer.parseInt(port == null || port.isEmpty() ? "-1" : port);
        RedisApp.saveCredential(host, p, password);
    }

    @Override
    public void delete(String id) throws Exception {
        RedisApp.deleteCredential(id);
    }

    private static String[] split(String key) {
        int colon = key.lastIndexOf(':');
        if (colon <= 0 || colon == key.length() - 1) return null;
        return new String[]{key.substring(0, colon), key.substring(colon + 1)};
    }

    private static List<String[]> paginate(List<Map<String, String>> rows, int pageNum, int pageSize, String[] listFields) {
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
