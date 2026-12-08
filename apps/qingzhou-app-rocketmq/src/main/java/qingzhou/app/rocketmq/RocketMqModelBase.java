package qingzhou.app.rocketmq;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import qingzhou.api.ModelBase;

/** RocketMQ 模型基类：安装路径、进程 PID、JMX 连接、列表过滤分页与管理命令的公共入口。 */
public class RocketMqModelBase extends ModelBase {

    public String getRocketMqBaseDir() {
        String basePath = getAppContext().getDetectedPath();
        if (basePath == null || basePath.isEmpty()) {
            throw new IllegalStateException("rocketmq path is empty");
        }
        // 启动脚本类路径形如 <base>/bin/../conf，探测到的路径含 bin/..，需归一化
        return canonical(basePath);
    }

    protected final long pid() {
        Long pid = getAppContext().getDetectedPid();
        if (pid == null) throw new RocketMqNotRunningException(getRocketMqBaseDir());
        return pid;
    }

    protected final <T> T read(RocketMqJmx.Reader<T> reader) throws Exception {
        return RocketMqJmx.read(getRocketMqBaseDir(), pid(), reader);
    }

    protected final RocketMqAdmin admin() {
        return RocketMqAdmin.get(getRocketMqBaseDir(), namesrvAddr());
    }

    /** Namesrv 地址优先取环境变量，其次 Broker 配置文件，最后回落到本地默认端口。 */
    private String namesrvAddr() {
        String env = System.getenv("NAMESRV_ADDR");
        if (env != null && !env.trim().isEmpty()) {
            return env.split("[;,]")[0].trim();
        }
        for (String name : new String[]{"broker-local.conf", "broker.conf"}) {
            File conf = new File(getRocketMqBaseDir(), "conf/" + name);
            String addr = RocketMqAdmin.namesrvFromConfig(conf);
            if (addr != null) return addr;
        }
        return "127.0.0.1:9876";
    }

    protected List<Map<String, String>> filterByQuery(List<Map<String, String>> data, Map<String, String> query) {
        if (query == null || query.isEmpty()) return data;
        return data.stream().filter(item -> matchesQuery(item, query)).collect(Collectors.toList());
    }

    private boolean matchesQuery(Map<String, String> item, Map<String, String> query) {
        for (Map.Entry<String, String> entry : query.entrySet()) {
            String queryValue = entry.getValue();
            if (queryValue != null && !queryValue.trim().isEmpty()) {
                String itemValue = item.get(entry.getKey());
                if (itemValue == null || !itemValue.toLowerCase().contains(queryValue.toLowerCase())) return false;
            }
        }
        return true;
    }

    protected List<String[]> buildListResult(List<Map<String, String>> data, int pageNum, int pageSize, String[] listFields) {
        int fromIndex = (pageNum - 1) * pageSize;
        int endIndex = Math.min(fromIndex + pageSize, data.size());
        List<String[]> result = new ArrayList<>();
        for (int i = fromIndex; i < endIndex; i++) {
            Map<String, String> item = data.get(i);
            result.add(Arrays.stream(listFields).map(field -> item.getOrDefault(field, "")).toArray(String[]::new));
        }
        return result;
    }

    private static String canonical(String path) {
        try {
            return new File(path).getCanonicalPath();
        } catch (IOException e) {
            throw new IllegalStateException("failed to resolve RocketMQ install path: " + path, e);
        }
    }
}
