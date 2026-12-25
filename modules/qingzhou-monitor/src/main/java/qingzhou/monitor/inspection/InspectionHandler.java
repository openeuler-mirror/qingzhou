package qingzhou.monitor.inspection;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

import org.osgi.service.component.annotations.*;
import qingzhou.common.Configs;
import qingzhou.http.server.*;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.monitor.history.HistoryMetricsCollector;

/**
 * 系统巡检接口。同一个 handler 按请求路径与方法分发——注册路径只能有一个：父子路径重叠会在注册期冲突。
 * <ul>
 * <li>GET /inspection?lang[&from][&to]：实时巡检（整个留存窗口），响应项带判定与分桶；保留给旧前端兜底</li>
 * <li>POST /inspection/history：立即巡检并记录，返回完整记录</li>
 * <li>GET /inspection/history：全部保留记录的头部、当前设置与最近一条的 id</li>
 * <li>GET /inspection/history/&lt;id&gt;?lang：某次巡检的完整正文，标题按语言解析</li>
 * <li>DELETE /inspection/history/&lt;id&gt;：删除一条</li>
 * <li>DELETE /inspection/history?ids=a,b,c：批量删除，响应 {deleted: 实际删除的条数}</li>
 * <li>PUT /inspection/settings：保存周期设置</li>
 * </ul>
 * 历史与设置要读盘、巡检要判定落盘，都不在网络 IO 线程上做：声明 async 后交业务线程写响应并自行收尾。
 */
@Component(configurationPid = "qingzhou-monitor", configurationPolicy = ConfigurationPolicy.REQUIRE,
        property = {HttpHandler.HANDLE_PATH + "=/inspection"})
public class InspectionHandler implements HttpHandler {
    private static final String TEXT = "text/plain; charset=UTF-8";
    private static final String PATH = "/inspection";
    private static final String HISTORY = "/history";
    private static final String SETTINGS = "/settings";
    private static final Set<String> WRITE_METHODS = new HashSet<>(Arrays.asList("PUT", "POST", "DELETE"));

    // 写操作（改设置/触发巡检/删记录）的角色闸门：未声明即拒绝，与 audit_roles/shell_roles 同口径；读接口保持开放
    private Set<String> inspectionRoles;

    @Reference
    private HistoryMetricsCollector collector;
    @Reference
    private InspectionService service;
    @Reference
    private Json json;
    @Reference
    private Logger logger;

    private volatile ThreadPoolExecutor workers;

    @Activate
    void activate(Map<String, String> config) {
        inspectionRoles = new HashSet<>(new Configs(config).splitList("inspection_roles"));
        workers = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(32), runnable -> {
            Thread thread = new Thread(runnable, "qz-inspection-history");
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    @Deactivate
    void deactivate() {
        ThreadPoolExecutor pool = workers;
        if (pool != null) pool.shutdownNow();
        workers = null;
    }

    @Override
    public void handle(HttpRequest request, HttpResponse response) throws Exception {
        String rest = rest(request.getPath());
        String method = request.getMethod() == null ? "" : request.getMethod().toUpperCase(Locale.ROOT);
        // 写操作须过角色闸门：巡检设置与记录属管理操作，不能对任意登录用户开放
        if (WRITE_METHODS.contains(method) && !writeAllowed(request)) {
            response.status(403).contentType(TEXT).send("Forbidden");
            return;
        }
        // 参数与请求体在网络 IO 线程上取好：解析可能惰性发生，不能留给业务线程
        String lang = request.getParameter("lang");

        if (rest.isEmpty() || "/".equals(rest)) {
            if (!"GET".equals(method)) {
                methodNotAllowed(response);
                return;
            }
            realtime(request, response);
            return;
        }
        if (SETTINGS.equals(rest)) {
            if (!"PUT".equals(method)) {
                methodNotAllowed(response);
                return;
            }
            byte[] body = request.getBody();
            async(response, () -> saveSettings(body, response));
            return;
        }
        if (HISTORY.equals(rest)) {
            if ("GET".equals(method)) {
                async(response, () -> send(response, service.listRecords()));
            } else if ("POST".equals(method)) {
                async(response, () -> record(lang, response));
            } else if ("DELETE".equals(method)) {
                // 批量删除：编号放在 ids 参数里，逗号分隔（与注册中心批量删除的约定一致）
                String ids = request.getParameter("ids");
                async(response, () -> remove(splitIds(ids), response));
            } else {
                methodNotAllowed(response);
            }
            return;
        }
        if (rest.startsWith(HISTORY + "/")) {
            String id = rest.substring(HISTORY.length() + 1);
            if (id.isEmpty() || id.contains("/")) {
                recordNotFound(response);
                return;
            }
            if ("GET".equals(method)) {
                async(response, () -> detail(id, lang, response));
            } else if ("DELETE".equals(method)) {
                async(response, () -> remove(id, response));
            } else {
                methodNotAllowed(response);
            }
            return;
        }
        response.status(404).contentType(TEXT).send("not found");
    }

    /**
     * 实时巡检：统计与判定都在请求时一次算完（与 v2 一致，不落盘）
     */
    private void realtime(HttpRequest request, HttpResponse response) throws Exception {
        long to = parse(request.getParameter("to"), System.currentTimeMillis());
        long from = parse(request.getParameter("from"), 0);
        if (from >= to) {
            response.status(400).contentType(TEXT).send("\"from\" must be earlier than \"to\"");
            return;
        }
        Map<String, Object> body = service.report(from, to, request.getParameter("lang"));
        evaluate(body);
        send(response, body);
    }

    /**
     * 按响应里实际生效的窗口（不超过留存时长）做判定
     */
    private void evaluate(Map<String, Object> body) {
        List<Map<String, Object>> items = InspectionService.itemsOf(body.get("items"));
        InspectionEvaluator.evaluate(items, new InspectionEvaluator.Context(
                number(body.get("from"), 0),
                number(body.get("to"), System.currentTimeMillis()),
                collector.intervalMillis(),
                number(body.get("collectedAt"), 0)));
    }

    private void record(String lang, HttpResponse response) throws Exception {
        Map<String, Object> body = service.record("manual", lang);
        if (body == null) {
            // 还没有任何留存数据：回实时口径的空结果，页面照常显示「暂无数据」，不写空记录
            Map<String, Object> empty = service.report(0, System.currentTimeMillis(), lang);
            evaluate(empty);
            send(response, empty);
            return;
        }
        send(response, body);
    }

    private void detail(String id, String lang, HttpResponse response) throws Exception {
        Map<String, Object> body = service.recordDetail(id, lang);
        if (body == null) {
            recordNotFound(response);
            return;
        }
        send(response, body);
    }

    /** 把逗号分隔的编号拆成列表；一个都没有时返回 400 */
    private List<String> splitIds(String ids) {
        if (ids == null) return Collections.emptyList();
        List<String> result = new ArrayList<>();
        for (String id : ids.split(",")) {
            if (!id.trim().isEmpty()) result.add(id.trim());
        }
        return result;
    }

    private void remove(List<String> ids, HttpResponse response) throws Exception {
        if (ids.isEmpty()) {
            response.status(400).contentType(TEXT).send("\"ids\" is required");
            return;
        }
        int deleted = service.delete(ids);
        response.contentTypeJsonUtf8().send("{\"deleted\":" + deleted + "}");
    }

    private void remove(String id, HttpResponse response) throws Exception {
        if (!service.delete(id)) {
            recordNotFound(response);
            return;
        }
        response.contentTypeJsonUtf8().send("{\"deleted\":true}");
    }

    private void saveSettings(byte[] raw, HttpResponse response) throws Exception {
        Map<?, ?> body;
        try {
            String text = raw == null || raw.length == 0 ? "{}" : new String(raw, StandardCharsets.UTF_8);
            Object parsed = json.fromJson(text, Map.class);
            if (!(parsed instanceof Map)) {
                throw new IllegalArgumentException("settings must be a json object");
            }
            body = (Map<?, ?>) parsed;
        } catch (Exception e) {
            response.status(400).contentType(TEXT).send("invalid settings: " + e.getMessage());
            return;
        }
        try {
            send(response, service.saveSettings(body));
        } catch (IllegalArgumentException e) {
            response.status(400).contentType(TEXT).send(String.valueOf(e.getMessage()));
        }
    }

    private void send(HttpResponse response, Object body) throws Exception {
        response.contentTypeJsonUtf8().send(json.toJson(body));
    }

    /**
     * 读盘与落盘不在网络 IO 线程上做：业务线程写完响应后自行收尾
     */
    private void async(HttpResponse response, Task task) {
        response.async();
        try {
            workers.execute(() -> {
                try {
                    task.run();
                } catch (Exception e) {
                    logger.warn("巡检请求处理失败: " + e);
                    try {
                        response.status(500).contentType(TEXT).send("inspection request failed");
                    } catch (RuntimeException ignored) {
                        // 响应已写出时无法再改状态，交给框架
                    }
                } finally {
                    response.finish();
                }
            });
        } catch (RejectedExecutionException e) {
            response.status(503).contentType(TEXT).send("服务繁忙，请稍后重试");
            response.finish();
        }
    }

    private interface Task {
        void run() throws Exception;
    }

    // 与 AuditLogHandler 同一判定：* 表示任意已登录用户；未配置角色即拒绝全部写操作
    private boolean writeAllowed(HttpRequest request) {
        String[] roles = request.getRoles();
        return inspectionRoles.contains("*")
                ? request.getPrincipal() != null
                : roles != null && !Collections.disjoint(inspectionRoles, Arrays.asList(roles));
    }

    private static void methodNotAllowed(HttpResponse response) {
        response.status(405).contentType(TEXT).send("method not allowed");
    }

    private static void recordNotFound(HttpResponse response) {
        response.status(404).contentType(TEXT).send("inspection record not found");
    }

    /**
     * 注册路径之后的部分：/monitor/inspection/history/xxx → /history/xxx
     */
    private static String rest(String path) {
        if (path == null) return "";
        int index = path.indexOf(PATH);
        while (index >= 0) {
            int end = index + PATH.length();
            if (end == path.length() || path.charAt(end) == '/') return path.substring(end);
            index = path.indexOf(PATH, index + 1);
        }
        return "";
    }

    private static long number(Object value, long defaultValue) {
        return value instanceof Number ? ((Number) value).longValue() : defaultValue;
    }

    private static long parse(String raw, long defaultValue) {
        if (raw == null || raw.trim().isEmpty()) return defaultValue;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
