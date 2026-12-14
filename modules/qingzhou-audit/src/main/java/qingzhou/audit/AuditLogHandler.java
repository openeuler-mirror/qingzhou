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
        property = {HttpHandler.HANDLE_PATH + "=/query"})
public class AuditLogHandler implements HttpHandler {
    private static final long DAY_MILLIS = 24L * 60 * 60 * 1000;
    private static final int MAX_PAGE_SIZE = 200;
    private static final int DEFAULT_PAGE_SIZE = 20;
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
        // 审计记录里有操作人和来源地址，只允许配置的角色查看；* 表示所有已登录用户
        String[] roles = httpRequest.getRoles();
        boolean allowed = allowedRoles.contains("*")
                ? httpRequest.getPrincipal() != null
                : roles != null && !Collections.disjoint(allowedRoles, Arrays.asList(roles));
        if (!allowed) {
            httpResponse.status(403).send("Forbidden");
            return;
        }

        long maxDays = maxRangeMillis / DAY_MILLIS;
        long to = longParam(httpRequest, "to", System.currentTimeMillis());
        long from = longParam(httpRequest, "from", to - DAY_MILLIS);
        if (from > to || to - from > maxRangeMillis) {
            sendClientError(httpResponse, "time range too long, max " + maxDays + " days");
            return;
        }

        // 页码收敛到 int 范围，分页位置 (page - 1) * size 因此不会溢出
        long page = Math.min(longParam(httpRequest, "page", 1), Integer.MAX_VALUE);
        int size = (int) Math.min(longParam(httpRequest, "size", DEFAULT_PAGE_SIZE), MAX_PAGE_SIZE);
        if (page < 1 || size < 1) {
            sendClientError(httpResponse, "page and size must be positive");
            return;
        }

        AuditLogReader.Result result = reader.query(from, to,
                param(httpRequest, "actor"), param(httpRequest, "action"), param(httpRequest, "result"),
                param(httpRequest, "keyword"),
                (page - 1) * size, size, System.currentTimeMillis() + QUERY_TIMEOUT_MILLIS);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total", result.total);
        data.put("truncated", result.truncated);
        data.put("maxDays", maxDays); // 最长可查的天数，页面据此限制时间范围
        data.put("items", result.items);
        httpResponse.contentTypeJsonUtf8()
                .send(json.toJson(Collections.singletonMap("data", data)));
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
