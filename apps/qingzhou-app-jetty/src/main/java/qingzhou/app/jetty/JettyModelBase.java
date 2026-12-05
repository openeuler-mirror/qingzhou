package qingzhou.app.jetty;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import qingzhou.api.ModelBase;
import qingzhou.api.Request;

/** Jetty 模型基类：共享探测路径兜底、监控 id 兜底与列表过滤/分页辅助。 */
public class JettyModelBase extends ModelBase {

    public String getJettyBaseDir() {
        String basePath = getAppContext().getDetectedPath();
        if (basePath == null || basePath.isEmpty()) {
            // 无探测路径时不能返回 null：后续会退化为"匹配任意 Jetty 进程"，可能连错实例
            throw new IllegalStateException("jetty path is empty");
        }
        return basePath;
    }

    /** 引擎每拍维护的目标 PID；进程重启后按次读取即拿到新值。 */
    protected final long pid() {
        Long pid = getAppContext().getDetectedPid();
        if (pid == null) throw new JettyNotRunningException(getJettyBaseDir());
        return pid;
    }

    protected final <T> T read(JettyProcess.Reader<T> reader) throws Exception {
        return JettyProcess.read(getJettyBaseDir(), pid(), reader);
    }

    /** 监视动作由前端以 POST /{model}/monitor + body{id} 调用，路径中无 id，需从参数兜底。 */
    static String monitorId(Request request) {
        String id = request.getId();
        if (id == null || id.isEmpty()) id = request.getParameter("id");
        if (id == null || id.isEmpty()) throw new IllegalArgumentException("缺少记录 id 参数");
        return id;
    }

    /** 仅对非空查询值做大小写不敏感的包含匹配。 */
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

    /** 按页截取数据集并投影为 listFields 对应的字符串行。 */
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
}
