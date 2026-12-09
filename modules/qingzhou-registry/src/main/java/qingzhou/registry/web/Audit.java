package qingzhou.registry.web;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Reference;
import qingzhou.common.Configs;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.json.Json;
import qingzhou.registry.audit.AuditLogReader;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/**
 * 审计记录查询：GET /registry/audit，按时间范围、操作人、操作、结果、关键字分页查询本实例的审计日志。
 * 日志文件的位置取自日志组件的配置，所以本组件读取的是 qingzhou-logger 的配置。
 */
@Component(configurationPid = "qingzhou-logger", configurationPolicy = ConfigurationPolicy.REQUIRE,
        property = HttpHandler.HANDLE_PATH + "=/audit", service = {Audit.class, HttpHandler.class})
public class Audit implements HttpHandler {
    // 单次查询最长用时：超时后返回已找到的部分，并告知结果不完整
    private static final long QUERY_TIMEOUT_MILLIS = 10_000L;
    private static final long DAY_MILLIS = 24L * 60 * 60 * 1000;
    // 没有指定时间范围时默认查最近一天
    private static final long DEFAULT_RANGE_MILLIS = DAY_MILLIS;
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 200;
    // 角色名由各部署自行定义（登录用户的角色），这里给出默认的管理角色，可通过配置替换
    private static final List<String> DEFAULT_ROLES = Arrays.asList("system", "admin");

    @Reference
    private Json json;

    private AuditLogReader reader;
    private Set<String> allowedRoles = Collections.emptySet();
    private long maxRangeMillis;

    @Activate
    public void init(Map<String, String> config) {
        Configs configs = new Configs(config);
        // 配置里是文件名模板（含 {date}、{count} 占位符），路径部分可以直接用，文件名模板交给 reader 匹配
        String configured = configs.notBlank("audit.writer_file.file");
        int slash = Math.max(configured.lastIndexOf('/'), configured.lastIndexOf('\\'));
        String[] dirSegments = (slash < 0 ? "" : configured.substring(0, slash)).split("[/\\\\]");
        Path auditDir = Paths.get(config.get("qingzhou.instance"), dirSegments);
        reader = new AuditLogReader(auditDir.toFile(), configured.substring(slash + 1));

        List<String> roles = configs.splitList("audit_roles");
        allowedRoles = new HashSet<>(roles.isEmpty() ? DEFAULT_ROLES : roles);
        // 单次查询的时间范围上限，默认 30 天，最多 180 天
        maxRangeMillis = DAY_MILLIS * configs.between("audit_query_max_days", 1, 180, 30);
    }

    @Override
    public void handle(HttpRequest httpRequest, HttpResponse httpResponse) throws Exception {
        // 审计记录里有操作人和来源地址，只允许配置的角色查看；* 表示所有已登录用户
        String[] roles = httpRequest.getRoles();
        boolean allowed = allowedRoles.contains("*")
                ? httpRequest.getPrincipal() != null
                : roles != null && !Collections.disjoint(allowedRoles, Arrays.asList(roles));
        if (!allowed) {
            httpResponse.status(403).send("Forbidden").finish();
            return;
        }

        long to = longParam(httpRequest.getParameter("to"), System.currentTimeMillis());
        long from = longParam(httpRequest.getParameter("from"), to - DEFAULT_RANGE_MILLIS);
        if (from > to || to - from > maxRangeMillis) {
            sendError(httpResponse, 400, "time range too long, max " + (maxRangeMillis / DAY_MILLIS) + " days");
            return;
        }
        int page = (int) longParam(httpRequest.getParameter("page"), 1);
        int size = (int) Math.min(longParam(httpRequest.getParameter("size"), DEFAULT_PAGE_SIZE), MAX_PAGE_SIZE);
        if (page < 1 || size < 1) {
            sendError(httpResponse, 400, "page and size must be positive");
            return;
        }

        AuditLogReader.Result result = reader.query(from, to,
                trimToNull(httpRequest.getParameter("actor")), trimToNull(httpRequest.getParameter("action")),
                trimToNull(httpRequest.getParameter("result")), trimToNull(httpRequest.getParameter("keyword")),
                (page - 1) * size, size, System.currentTimeMillis() + QUERY_TIMEOUT_MILLIS);

        List<Map<String, Object>> items = new ArrayList<>();
        for (AuditLogReader.Entry entry : result.entries) {
            Map<String, Object> item = new HashMap<>(entry.fields);
            item.put("time", entry.time);
            items.add(item);
        }
        Map<String, Object> data = new HashMap<>();
        data.put("total", result.total);
        data.put("truncated", result.truncated);
        // 最长可查的天数，页面据此限制时间范围
        data.put("maxDays", maxRangeMillis / DAY_MILLIS);
        data.put("items", items);
        Map<String, Object> body = new HashMap<>();
        body.put("data", data);
        httpResponse.contentTypeJsonUtf8().send(json.toJson(body));
    }

    private void sendError(HttpResponse httpResponse, int status, String message) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("success", false);
        body.put("msg", message);
        httpResponse.status(status).contentTypeJsonUtf8().send(json.toJson(body));
    }

    private static long longParam(String value, long defaultValue) {
        if (value == null || value.trim().isEmpty()) return defaultValue;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
