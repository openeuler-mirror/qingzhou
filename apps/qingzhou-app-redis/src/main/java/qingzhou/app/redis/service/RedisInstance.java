package qingzhou.app.redis.service;

import java.util.*;

import qingzhou.api.InputType;
import qingzhou.api.Request;
import qingzhou.api.action.*;
import qingzhou.api.annotations.*;
import qingzhou.app.redis.RedisApp;
import qingzhou.app.redis.RedisModelBase;

@Model(code = "redisInstance", icon = "Cpu", menu = "", order = 0, roles = "viewer,operator,admin",
        name = {"实例管理", "en:Instance Manager"},
        info = {"只读展示本机自动探测到的 Redis 实例（单机/主从/哨兵/集群），支持切换当前实例。",
                "en:Read-only list of auto-detected Redis instances, switch the active one."})

@OverrideDefaultActions(@ModelAction(code = "namespace", icon = "Switch",
        name = {"切换", "en:Switch"}, list = true,
        display = "status!=待补凭据&status!=未运行",
        confirm = {"确认切换到该 Redis 实例？", "en:Confirm switch to this Redis instance?"},
        info = {"切换到该 Redis 实例连接", "en:Switch to this Redis instance connection"}))

public class RedisInstance extends RedisModelBase implements Page, Show, Namespace {

    @ModelField(id = true, list = true, show = true, readonly = true, name = {"ID", "en:ID"},
            info = {"实例唯一标识（探测去重键）", "en:Unique instance ID (detection dedup key)"})
    public String id;

    @ModelField(list = true, show = true, search = true, readonly = true, name = {"实例名称", "en:Instance Name"},
            info = {"实例显示名，带形态/角色标注", "en:Instance display name with topology/role"})
    public String instanceName;

    @ModelField(list = true, show = true, readonly = true,
            options = {"standalone", "replication", "sentinel", "cluster"},
            color = {"standalone:#67C23A", "replication:#409EFF", "sentinel:#E6A23C", "cluster:#909399"},
            name = {"部署形态", "en:Topology"},
            info = {"单机 / 主从复制 / 哨兵 / 集群", "en:standalone / replication / sentinel / cluster"})
    public String topology;

    @ModelField(list = true, show = true, readonly = true,
            options = {"master", "replica", "sentinel", "node"},
            color = {"master:#F56C6C", "replica:#E6A23C", "sentinel:#909399", "node:#409EFF"},
            name = {"角色", "en:Role"},
            info = {"当前节点角色", "en:Node role"})
    public String role;

    @ModelField(list = true, show = true, readonly = true, name = {"主机地址", "en:Host"},
            info = {"连接地址", "en:Connect host"})
    public String host;

    @ModelField(list = true, show = true, numeric = true, readonly = true, name = {"端口", "en:Port"},
            info = {"连接端口", "en:Connect port"})
    public String port;

    @ModelField(show = true, readonly = true, input_type = InputType.textarea, name = {"节点/关联", "en:Nodes"},
            info = {"集群节点列表或主从关联", "en:Cluster nodes or replication link"})
    public String nodes;

    @ModelField(show = true, readonly = true, name = {"探测路径", "en:Detected Path"},
            info = {"redis 可执行文件所在目录", "en:Directory of the redis executable"})
    public String detectedPath;

    @ModelField(list = true, show = true, readonly = true, name = {"进程", "en:PID"},
            info = {"redis 进程 ID", "en:Redis process ID"})
    public String pid;

    @ModelField(list = true, show = true, readonly = true,
            color = {"是:#67C23A", "否:#909399"}, name = {"当前活跃", "en:Active"},
            info = {"是否为当前活跃连接", "en:Whether this is the active connection"})
    public String active;

    @ModelField(list = true, show = true, readonly = true, name = {"连接状态", "en:Status"},
            info = {"连接状态", "en:Connection status"})
    public String status;

    @ModelField(show = true, readonly = true, name = {"版本", "en:Version"},
            info = {"Redis 版本号，用于功能可用性判断", "en:Redis version, used for capability gating"})
    public String version;

    @Override
    public void namespace(String id) throws Exception {
        if (id != null && !id.isEmpty()) {
            Map<String, String> config = RedisApp.getInstances().get(id);
            if (config == null) {
                for (Map.Entry<String, Map<String, String>> entry : RedisApp.getInstances().entrySet()) {
                    if (id.equals(entry.getValue().get("id"))) {
                        config = entry.getValue();
                        break;
                    }
                }
            }
            // 未运行/待补凭据（无进程或连不上）的实例不可切换，避免前端切换器选中后连接失败
            String status = config != null ? config.getOrDefault("status", "") : "";
            if ("未运行".equals(status) || "待补凭据".equals(status)) {
                throw new Exception("该实例未运行或不可达，无法切换");
            }
        }
        String previousName = RedisApp.getCurrentInstanceName();
        try {
            if (id != null && !id.isEmpty()) {
                RedisApp.activateInstance(id);
            } else {
                RedisApp.deactivateInstance();
            }
        } catch (Exception e) {
            if (previousName != null && RedisApp.getInstances().containsKey(previousName)) {
                try {
                    RedisApp.activateInstance(previousName);
                } catch (Exception restoreEx) {
                }
            }
            throw e;
        }
    }

    @Override
    public String current() {
        String currentName = RedisApp.getCurrentInstanceName();
        return currentName == null || currentName.isEmpty() ? null : currentName;
    }

    @ModelAction(name = {"PING", "en:Ping"}, list_head = true,
            info = {"PING 当前实例，验证连接延迟", "en:Ping the active instance to verify connectivity"})
    public void ping(Request request) throws Exception {
        long latency = getRedisUtil().latencyPing();
        if (latency < 0) {
            throw new Exception("PING 探测失败");
        }
    }

    @ModelAction(name = {"重新连接", "en:Reconnect"}, list_head = true,
            confirm = {"确认重新连接当前实例？", "en:Confirm reconnect to the active instance?"},
            info = {"关闭并重新初始化当前实例连接", "en:Close and reinitialize the active instance connection"})
    public void reconnect(Request request) throws Exception {
        String current = RedisApp.getCurrentInstanceName();
        if (current == null) {
            throw new Exception("未切换到任何实例");
        }
        RedisApp.activateInstance(current);
    }

    @Override
    public List<String[]> page(int pageNum, int pageSize, Map<String, String> query, String[] listFields) throws Exception {
        String searchKey = query != null ? query.get("instanceName") : null;
        List<Map<String, String>> rows = new ArrayList<>();
        for (Map.Entry<String, Map<String, String>> entry : RedisApp.getInstances().entrySet()) {
            String name = entry.getValue().getOrDefault("name", entry.getKey());
            if (searchKey != null && !searchKey.isEmpty()
                    && !name.toLowerCase().contains(searchKey.toLowerCase())) {
                continue;
            }
            rows.add(toDisplay(entry.getKey(), entry.getValue()));
        }

        int start = (pageNum - 1) * pageSize;
        if (start >= rows.size()) return new ArrayList<>();
        int end = Math.min(start + pageSize, rows.size());
        List<String[]> result = new ArrayList<>();
        for (Map<String, String> row : rows.subList(start, end)) {
            result.add(project(row, listFields));
        }
        return result;
    }

    @Override
    public int total(Map<String, String> query) {
        String searchKey = query != null ? query.get("instanceName") : null;
        if (searchKey == null || searchKey.isEmpty()) {
            return RedisApp.getInstances().size();
        }
        int count = 0;
        for (Map<String, String> config : RedisApp.getInstances().values()) {
            String name = config.getOrDefault("name", "");
            if (name.toLowerCase().contains(searchKey.toLowerCase())) count++;
        }
        return count;
    }

    @Override
    public boolean contains(String id) {
        return RedisApp.getInstances().containsKey(id);
    }

    @Override
    public Map<String, String> show(String id) throws Exception {
        Map<String, String> config = RedisApp.getInstances().get(id);
        if (config == null) throw new Exception("实例不存在: " + id);
        return toDisplay(id, config);
    }

    private Map<String, String> toDisplay(String key, Map<String, String> config) {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("id", config.getOrDefault("id", key));
        data.put("instanceName", config.getOrDefault("name", key));
        data.put("topology", config.getOrDefault("topology", "standalone"));
        data.put("role", config.getOrDefault("role", "master"));
        data.put("host", displayHost(config));
        data.put("port", config.getOrDefault("port", "6379"));
        data.put("nodes", config.getOrDefault("nodes", ""));
        data.put("detectedPath", config.getOrDefault("detectedPath", ""));
        data.put("pid", config.getOrDefault("pid", ""));
        data.put("version", config.getOrDefault("version", ""));

        boolean isActive = key.equals(RedisApp.getCurrentInstanceName());
        data.put("active", isActive ? "是" : "否");
        data.put("status", statusOf(config, isActive));
        return data;
    }

    private String displayHost(Map<String, String> config) {
        String host = config.getOrDefault("host", "127.0.0.1");
        String serverIp = config.getOrDefault("serverIp", "");
        if ("127.0.0.1".equals(host) && !serverIp.isEmpty()) {
            return serverIp;
        }
        return host;
    }

    private String statusOf(Map<String, String> config, boolean isActive) {
        String detected = config.getOrDefault("status", "可达");
        if (!isActive) return detected;
        boolean connected = RedisApp.getRedisUtil() != null && RedisApp.getRedisUtil().isConnected();
        if (connected) return "已连接";
        return "待补凭据".equals(detected) ? "待补凭据" : "未连接";
    }

    private String[] project(Map<String, String> row, String[] listFields) {
        String[] values = new String[listFields.length];
        for (int i = 0; i < listFields.length; i++) {
            values[i] = row.getOrDefault(listFields[i], "");
        }
        return values;
    }
}
