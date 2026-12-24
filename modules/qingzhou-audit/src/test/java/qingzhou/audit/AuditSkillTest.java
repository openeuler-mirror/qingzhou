package qingzhou.audit;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import qingzhou.ai.ToolInterceptor;
import qingzhou.audit.ai.AuditTool;
import qingzhou.audit.ai.AuditToolGuard;
import qingzhou.json.impl.JsonImpl;

/**
 * 审计 AI 技能：查询复用 HTTP 同一口径、audit_roles 闸门、分页/时间范围校验、工具与拦截器行为。
 */
public class AuditSkillTest {
    private Path dir;
    private final JsonImpl json = new JsonImpl();

    @BeforeMethod
    public void setUp() throws Exception {
        json.init();
        dir = Files.createTempDirectory("audit-skill-test");
        write("audit_2026-12-10_0.log",
                line("2026-12-10 08:00:00.000", "alice", "login", "success", ""),
                line("2026-12-10 09:00:00.000", "alice", "update", "success", "name changed"),
                line("2026-12-10 10:00:00.000", "bob", "update", "failure", "forbidden"));
    }

    @AfterMethod
    public void tearDown() throws IOException {
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    private AuditLogHandler handler(List<String> allowedRoles) throws Exception {
        AuditLogHandler handler = new AuditLogHandler();
        set(handler, "reader", new AuditLogReader(dir.toFile(), "audit_{date:yyyy-MM-dd}_{count}.log"));
        set(handler, "allowedRoles", new java.util.HashSet<>(allowedRoles));
        set(handler, "maxRangeMillis", 30 * AuditLogHandler.DAY_MILLIS);
        return handler;
    }

    private AuditTool tool(AuditLogHandler handler) throws Exception {
        AuditTool tool = new AuditTool();
        set(tool, "handler", handler);
        set(tool, "json", json);
        return tool;
    }

    private AuditToolGuard guard(AuditLogHandler handler) throws Exception {
        AuditToolGuard guard = new AuditToolGuard();
        set(guard, "handler", handler);
        return guard;
    }

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }

    private void write(String name, String... lines) throws IOException {
        Files.write(dir.resolve(name), String.join("\n", lines).getBytes(StandardCharsets.UTF_8));
    }

    private static String line(String time, String actor, String action, String result, String detail) {
        return "time=\"" + time + "\" actor=\"" + actor + "\" action=\"" + action
                + "\" targetType=\"app\" targetId=\"demo\" result=\"" + result
                + "\" clientIp=\"10.0.0.1\" traceId=\"t1\" detail=\"" + detail + "\"";
    }

    private static long millis(int y, int mo, int d, int h, int mi, int s) {
        return LocalDateTime.of(y, mo, d, h, mi, s).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private static long from() {
        return millis(2026, 12, 10, 0, 0, 0);
    }

    private static long to() {
        return millis(2026, 12, 10, 23, 0, 0);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> data) {
        return (List<Map<String, Object>>) data.get("items");
    }

    // ---- handler.query：复用 reader，返回 total/truncated/maxDays/items ----

    @Test
    public void query_returnsDataWithTotalAndMaxDays() throws Exception {
        Map<String, Object> data = handler(Arrays.asList("admin")).query(from(), to(), null, null, null, null, 1, 20);
        Assert.assertEquals(data.get("total"), 3);
        Assert.assertEquals(data.get("maxDays"), 30L);
        Assert.assertEquals(data.get("truncated"), false);
        Assert.assertEquals(items(data).size(), 3);
        Assert.assertEquals(items(data).get(0).get("actor"), "bob"); // 新到旧
    }

    @Test
    public void query_filtersAndPaginates() throws Exception {
        AuditLogHandler h = handler(Arrays.asList("admin"));
        Assert.assertEquals(h.query(from(), to(), "alice", null, null, null, 1, 20).get("total"), 2);
        Assert.assertEquals(h.query(from(), to(), null, null, "failure", null, 1, 20).get("total"), 1);
        Map<String, Object> page = h.query(from(), to(), null, null, null, null, 2, 2);
        Assert.assertEquals(page.get("total"), 3);
        Assert.assertEquals(items(page).size(), 1);
    }

    @Test(expectedExceptions = IllegalArgumentException.class)
    public void query_rejectsRangeTooLong() throws Exception {
        long to = to();
        handler(Arrays.asList("admin")).query(to - 31 * AuditLogHandler.DAY_MILLIS, to, null, null, null, null, 1, 20);
    }

    @Test(expectedExceptions = IllegalArgumentException.class)
    public void query_rejectsFromAfterTo() throws Exception {
        handler(Arrays.asList("admin")).query(to(), from(), null, null, null, null, 1, 20);
    }

    @Test(expectedExceptions = IllegalArgumentException.class)
    public void query_rejectsNonPositivePage() throws Exception {
        handler(Arrays.asList("admin")).query(from(), to(), null, null, null, null, 0, 20);
    }

    // ---- isAllowed：audit_roles 闸门 ----

    @Test
    public void isAllowed_specificRoles() throws Exception {
        AuditLogHandler h = handler(Arrays.asList("admin", "auditor"));
        Assert.assertTrue(h.isAllowed("u", new String[]{"auditor"}));
        Assert.assertFalse(h.isAllowed("u", new String[]{"viewer"}));
        Assert.assertFalse(h.isAllowed("u", null));
        Assert.assertTrue(h.isAllowed(null, new String[]{"admin"})); // 非 * 时只看角色
    }

    @Test
    public void isAllowed_wildcardRequiresLogin() throws Exception {
        AuditLogHandler h = handler(Arrays.asList("*"));
        Assert.assertTrue(h.isAllowed("u", new String[]{"viewer"}));
        Assert.assertFalse(h.isAllowed(null, new String[]{"viewer"}));
    }

    // ---- AuditTool：委托查询并返回 JSON ----

    @Test
    public void tool_invokeReturnsJson() throws Exception {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("from", from());
        args.put("to", to());
        args.put("actor", "alice");
        Map<String, Object> data = json.fromJson(tool(handler(Arrays.asList("admin"))).invoke(args), Map.class);
        Assert.assertEquals(((Number) data.get("total")).intValue(), 2);
        Assert.assertNotNull(data.get("items"));
    }

    @Test
    public void tool_invalidRangeReturnsMessage() throws Exception {
        Map<String, Object> args = new LinkedHashMap<>();
        long to = to();
        args.put("to", to);
        args.put("from", to - 31 * AuditLogHandler.DAY_MILLIS);
        String out = tool(handler(Arrays.asList("admin"))).invoke(args);
        Assert.assertTrue(out.contains("time range too long"), out);
    }

    // ---- AuditToolGuard：按 audit_roles fail-closed，不拦截其他工具 ----

    private static ToolInterceptor.InterceptorContext ctx(String principal, String[] roles) {
        return new ToolInterceptor.InterceptorContext() {
            public String getPrincipal() { return principal; }
            public String[] getRoles() { return roles; }
            public String getClientIp() { return "10.0.0.1"; }
            public String getUserAgent() { return "test"; }
            public String getTraceId() { return "t1"; }
        };
    }

    @Test
    public void guard_allowsAuthorizedAndDeniesOthers() throws Exception {
        AuditToolGuard g = guard(handler(Arrays.asList("admin")));
        Assert.assertNull(g.intercept(AuditTool.TOOL_NAME, new LinkedHashMap<>(), ctx("u", new String[]{"admin"})));
        Assert.assertNotNull(g.intercept(AuditTool.TOOL_NAME, new LinkedHashMap<>(), ctx("u", new String[]{"viewer"})));
    }

    @Test
    public void guard_ignoresOtherTools() throws Exception {
        AuditToolGuard g = guard(handler(Arrays.asList("admin")));
        Assert.assertNull(g.intercept("SomeOtherTool", new LinkedHashMap<>(), ctx("u", new String[]{"viewer"})));
    }
}