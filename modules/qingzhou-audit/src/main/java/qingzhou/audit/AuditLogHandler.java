package qingzhou.audit;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

import org.osgi.service.cm.ConfigurationAdmin;
import org.osgi.service.component.annotations.*;
import qingzhou.common.Configs;
import qingzhou.http.server.*;
import qingzhou.json.Json;

/**
 * 审计记录查询，按时间范围、操作人、操作、结果、关键字分页查询本实例的审计日志。
 */
@Component(configurationPid = "qingzhou-audit", configurationPolicy = ConfigurationPolicy.REQUIRE,
        property = {HttpHandler.HANDLE_PATH + "=/query"},
        service = {AuditLogHandler.class, HttpHandler.class})
public class AuditLogHandler implements HttpHandler {
    public static final long DAY_MILLIS = 24L * 60 * 60 * 1000;
    private static final int MAX_PAGE_SIZE = 200;
    public static final int DEFAULT_PAGE_SIZE = 20;
    private static final long QUERY_TIMEOUT_MILLIS = 10_000L;

    @Reference
    private ConfigurationAdmin configAdmin;
    @Reference
    private Json json;

    private AuditLogReader reader;
    private Set<String> allowedRoles;
    private long maxRangeMillis;

    @Activate
    public void init(Map<String, String> config) throws IOException {
        // 对应配置文件 qingzhou-logger."audit".*
        Dictionary<String, Object> loggerConfig = configAdmin.getConfiguration("qingzhou-logger", null).getProperties();
        String auditFileConfigured = String.valueOf(loggerConfig.get("audit.writer_file.file"));
        int slash = Math.max(auditFileConfigured.lastIndexOf('/'), auditFileConfigured.lastIndexOf('\\'));
        Path auditDir = Paths.get(config.get("qingzhou.instance"))
                .resolve(slash < 0 ? "." : auditFileConfigured.substring(0, slash));
        reader = new AuditLogReader(auditDir.toFile(), auditFileConfigured.substring(slash + 1));

        Configs configs = new Configs(config);
        allowedRoles = new HashSet<>(configs.splitList("audit_roles"));
        maxRangeMillis = DAY_MILLIS * configs.between("query_max_days", 1, 180, 30);
    }

    @Override
    public void handle(HttpRequest httpRequest, HttpResponse httpResponse) throws Exception {
        if (!isAllowed(httpRequest.getPrincipal(), httpRequest.getRoles())) {
            httpResponse.status(403).send("Forbidden");
            return;
        }
        long to = longParam(httpRequest, "to", System.currentTimeMillis());
        long from = longParam(httpRequest, "from", to - DAY_MILLIS);
        long page = longParam(httpRequest, "page", 1);
        long size = longParam(httpRequest, "size", DEFAULT_PAGE_SIZE);
        try {
            Map<String, Object> data = query(from, to,
                    param(httpRequest, "actor"), param(httpRequest, "action"), param(httpRequest, "result"),
                    param(httpRequest, "keyword"), page, size);
            httpResponse.contentTypeJsonUtf8().send(json.toJson(Collections.singletonMap("data", data)));
        } catch (IllegalArgumentException e) {
            sendClientError(httpResponse, e.getMessage());
        }
    }

    /**
     * 审计记录含操作人与来源地址，只允许配置的角色查看；* 表示所有已登录用户。
     * HTTP 与 AI 工具共用此闸门，避免任一通道绕过 audit_roles。
     */
    public boolean isAllowed(String principal, String[] roles) {
        return allowedRoles.contains("*")
                ? principal != null
                : roles != null && !Collections.disjoint(allowedRoles, Arrays.asList(roles));
    }

    /**
     * 按时间范围与条件分页查询本实例审计日志，返回 total/truncated/maxDays/items。
     * 时间范围超限或分页非法抛 IllegalArgumentException：HTTP 回 400，AI 工具回错误提示。
     */
    public Map<String, Object> query(long from, long to, String actor, String action, String result,
                                     String keyword, long page, long size) throws IOException {
        long maxDays = maxRangeMillis / DAY_MILLIS;
        if (from > to || to - from > maxRangeMillis) {
            throw new IllegalArgumentException("time range too long, max " + maxDays + " days");
        }
        // 页码收敛到 int 范围，分页位置 (page - 1) * size 因此不会溢出
        long p = Math.min(page, Integer.MAX_VALUE);
        int s = (int) Math.min(size, MAX_PAGE_SIZE);
        if (p < 1 || s < 1) {
            throw new IllegalArgumentException("page and size must be positive");
        }
        AuditLogReader.Result r = reader.query(from, to, actor, action, result, keyword,
                (p - 1) * s, s, System.currentTimeMillis() + QUERY_TIMEOUT_MILLIS);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total", r.total);
        data.put("truncated", r.truncated);
        data.put("maxDays", maxDays); // 最长可查的天数，页面据此限制时间范围
        data.put("items", r.items);
        return data;
    }

    private void sendClientError(HttpResponse httpResponse, String message) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("success", false);
        body.put("msg", message);
        httpResponse.status(400).contentTypeJsonUtf8().send(json.toJson(body));
    }

    private static long longParam(HttpRequest httpRequest, String name, long defaultValue) {
        String value = httpRequest.getParameter(name);
        if (value == null || value.trim().isEmpty()) return defaultValue;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * 查询条件：去空白，空值表示不限
     */
    private static String param(HttpRequest httpRequest, String name) {
        String value = httpRequest.getParameter(name);
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
