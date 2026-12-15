package qingzhou.app.redis.service;

import java.util.*;

import qingzhou.api.InputType;
import qingzhou.api.Request;
import qingzhou.api.action.Page;
import qingzhou.api.annotations.Model;
import qingzhou.api.annotations.ModelAction;
import qingzhou.api.annotations.ModelField;
import qingzhou.app.redis.RedisModelBase;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.params.ClientKillParams;

@Model(code = "clientList", icon = "UserFilled", menu = "redis-ops", order = 3, roles = "viewer,operator,admin",
        name = {"客户端列表", "en:Client List"},
        info = {"查看所有已连接的 Redis 客户端信息。", "en:View all connected Redis client information."})
public class ClientList extends RedisModelBase implements Page {

    @ModelField(id = true, list = true, show = true, readonly = true, name = {"客户端 ID", "en:Client ID"}, info = {"客户端连接的唯一标识", "en:Unique identifier of the client connection"})
    public String clientId;
    @ModelField(list = true, show = true, readonly = true, search = true, name = {"客户端地址", "en:Client Address"}, info = {"客户端连接的 IP 地址和端口", "en:IP address and port of the client connection"})
    public String clientAddr;
    @ModelField(list = true, show = true, readonly = true, name = {"客户端名称", "en:Client Name"}, info = {"通过 CLIENT SETNAME 设置的客户端名称", "en:Client name set via CLIENT SETNAME"})
    public String clientName;
    @ModelField(list = true, show = true, readonly = true, numeric = true, name = {"连接时长(秒)", "en:Age(sec)"}, info = {"客户端连接的总持续时间", "en:Total duration of the connection in seconds"})
    public String age;
    @ModelField(list = true, show = true, readonly = true, numeric = true, name = {"空闲时间(秒)", "en:Idle(sec)"}, info = {"客户端连接的空闲时间", "en:Idle time of the connection in seconds"})
    public String idle;
    @ModelField(list = true, show = true, readonly = true, name = {"数据库", "en:Database"}, info = {"当前使用的数据库编号", "en:Current database index"})
    public String db;
    @ModelField(list = true, show = true, readonly = true, name = {"最后命令", "en:Last Command"}, info = {"客户端最后执行的命令", "en:Last command executed by the client"})
    public String cmd;

    @ModelField(search = true, add = false, show = false, update = false,
            input_type = InputType.select,
            options = {"age", "idle", "addr"},
            name = {"排序", "en:Sort By"},
            info = {"连接时长 age / 空闲时间 idle 降序，客户端地址 addr 升序", "en:Sort by age or idle desc, or addr asc"})
    public String sortBy;

    @Override
    public List<String[]> page(int pageNum, int pageSize, Map<String, String> query, String[] listFields) throws Exception {
        List<String[]> allClients = collectAllClients();
        String searchAddr = query != null ? query.get("clientAddr") : null;
        if (searchAddr != null && !searchAddr.isEmpty()) {
            allClients.removeIf(row -> !row[1].toLowerCase().contains(searchAddr.toLowerCase()));
        }
        sortClients(allClients, query != null ? query.get("sortBy") : null);
        int start = (pageNum - 1) * pageSize;
        if (start >= allClients.size()) return new ArrayList<>();
        int end = Math.min(start + pageSize, allClients.size());
        return allClients.subList(start, end);
    }

    /** 默认按连接时长降序；可选空闲时间降序或客户端地址升序。 */
    private void sortClients(List<String[]> rows, String sortBy) {
        String key = sortBy == null || sortBy.isEmpty() ? "age" : sortBy;
        Comparator<String[]> comparator;
        switch (key) {
            case "idle":
                comparator = Comparator.comparingLong((String[] row) -> parseLong(row[4])).reversed();
                break;
            case "addr":
                comparator = Comparator.comparing((String[] row) -> row[1]);
                break;
            default:
                comparator = Comparator.comparingLong((String[] row) -> parseLong(row[3])).reversed();
        }
        rows.sort(comparator);
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    @Override
    public int total(Map<String, String> query) {
        String searchAddr = query != null ? query.get("clientAddr") : null;
        if (searchAddr == null || searchAddr.isEmpty()) {
            if (getRedisUtil().isCluster()) {
                int[] total = {0};
                getRedisUtil().executeOnAllClusterNodes(jedis -> {
                    String list = jedis.clientList();
                    total[0] += list != null ? list.split("\n").length : 0;
                });
                return total[0];
            }
            return getRedisUtil().execute(jedis -> {
                String list = jedis.clientList();
                return list != null ? list.split("\n").length : 0;
            });
        }
        List<String[]> allClients = collectAllClients();
        allClients.removeIf(row -> !row[1].toLowerCase().contains(searchAddr.toLowerCase()));
        return allClients.size();
    }

    @Override
    public boolean contains(String id) {
        if (id == null || id.isEmpty()) return false;
        for (String[] row : collectAllClients()) {
            if (id.equals(row[0])) return true;
        }
        return false;
    }

    @ModelAction(code = "kill", icon = "SwitchButton", name = {"断开连接", "en:Kill"},
            info = {"断开该客户端连接（CLIENT KILL）", "en:Disconnect this client (CLIENT KILL)"},
            roles = "operator,admin",
            confirm = {"确认断开该客户端连接？使用该连接的业务会立即受影响", "en:Confirm killing this client connection?"})
    public void kill(Request request) throws Exception {
        String id = request.getId();
        // 集群下客户端 ID 各节点独立、可能重复，故以地址作为行标识；单机仍按客户端 ID 定位
        String addr = id != null && id.contains(":") ? id : findAddrById(id);
        if (addr == null || !addr.contains(":")) {
            throw new Exception("客户端不存在或已断开: " + id);
        }
        int idx = addr.lastIndexOf(':');
        String ip = addr.substring(0, idx);
        int port;
        try {
            port = Integer.parseInt(addr.substring(idx + 1));
        } catch (NumberFormatException e) {
            throw new Exception("无法解析客户端地址: " + addr);
        }
        // 集群下在各节点都执行 ADDR 过滤：目标连接只存在于其所在节点，其余节点不命中
        if (getRedisUtil().isCluster()) {
            ClientKillParams filter = ClientKillParams.clientKillParams().addr(ip, port);
            long[] killed = {0};
            getRedisUtil().executeOnAllMastersOrThrow(jedis -> killed[0] += jedis.clientKill(filter));
            if (killed[0] == 0) throw new Exception("客户端不存在或已断开: " + id);
        } else {
            getRedisUtil().execute(jedis -> {
                jedis.clientKill(ip, port);
                return null;
            });
        }
    }

    private String findAddrById(String clientId) {
        for (String[] row : collectAllClients()) {
            if (clientId.equals(row[0])) return row[1];
        }
        return null;
    }

    /**
     * 采集全部客户端行：集群遍历所有节点，单机直接执行。
     */
    private List<String[]> collectAllClients() {
        List<String[]> allClients = Collections.synchronizedList(new ArrayList<>());
        boolean cluster = getRedisUtil().isCluster();
        if (cluster) {
            getRedisUtil().executeOnAllClusterNodes(jedis -> collectClientList(jedis, allClients, true));
        } else {
            getRedisUtil().execute(jedis -> {
                collectClientList(jedis, allClients, false);
                return null;
            });
        }
        return allClients;
    }

    private void collectClientList(Jedis jedis, List<String[]> collector, boolean cluster) {
        String clientListStr = jedis.clientList();
        if (clientListStr == null || clientListStr.isEmpty()) return;

        for (String line : clientListStr.split("\n")) {
            line = line.trim();
            if (line.isEmpty()) continue;

            Map<String, String> props = new LinkedHashMap<>();
            for (String part : line.split(" ")) {
                int eqIdx = part.indexOf('=');
                if (eqIdx > 0) {
                    props.put(part.substring(0, eqIdx), part.substring(eqIdx + 1));
                }
            }

            String[] row = new String[7];
            // 集群下 clientId 各节点独立、可能重复，改用客户端地址作唯一行标识
            row[0] = cluster ? props.getOrDefault("addr", "-") : props.getOrDefault("id", "-");
            row[1] = props.getOrDefault("addr", "-");
            row[2] = props.getOrDefault("name", "");
            row[3] = props.getOrDefault("age", "0");
            row[4] = props.getOrDefault("idle", "0");
            row[5] = props.getOrDefault("db", "0");
            row[6] = props.getOrDefault("cmd", "");
            collector.add(row);
        }
    }
}
