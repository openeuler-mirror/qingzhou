package qingzhou.registry.web;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import org.testng.Assert;
import org.testng.annotations.*;
import qingzhou.api.FieldType;
import qingzhou.dto.RequestImpl;
import qingzhou.dto.meta.App;
import qingzhou.dto.meta.AppMeta;
import qingzhou.dto.meta.Model;
import qingzhou.dto.meta.ModelAction;
import qingzhou.dto.meta.ModelField;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.json.Json;
import qingzhou.json.impl.JsonImpl;
import qingzhou.logger.Logger;
import qingzhou.logger.audit.AuditEvent;
import qingzhou.logger.audit.AuditLogger;
import qingzhou.registry.AppStub;
import qingzhou.registry.PermissionChecker;
import qingzhou.registry.Registry;
import qingzhou.registry.impl.builtin.BuiltinAppHandler;
import qingzhou.registry.impl.builtin.IconAppHandler;
import qingzhou.registry.impl.builtin.OverviewAppHandler;

/**
 * 中心自答请求的口径推导：权限闸门与模型审计由处理器的 modelBacked 声明决定，与分派共用同一匹配规则。
 * <ul>
 * <li>系统约定请求（icon，modelBacked=false）：只查应用级角色，被拒不写模型审计；</li>
 * <li>平台实现的模型动作（overview，modelBacked=true）：入口仍走模型级校验，被拒写审计，
 * 组合时对来源模型逐个再校验；流式入口与聚合入口行为一致。</li>
 * </ul>
 */
public class BuiltinDispatchTest {
    private static final String BOUNDARY = "QzBuiltinBoundary";

    private Path workDir;
    private Invoke invoke;
    private RecordingPermissions permissions;
    private List<AuditEvent> audits;
    private List<String> appInvocations;
    private List<String> appInvocationTargets;
    private Map<String, List<Map<String, String>>> pageRows;
    private App app;
    private CapturedResponse response;
    private Json json;

    @BeforeMethod
    public void setUp() throws Exception {
        workDir = Files.createTempDirectory("qingzhou-builtin-dispatch-test");
        json = newJson();

        permissions = new RecordingPermissions();
        audits = new ArrayList<>();
        appInvocations = new ArrayList<>();
        appInvocationTargets = new ArrayList<>();
        pageRows = new HashMap<>();
        app = baseApp();

        invoke = new Invoke();
        setField(invoke, "registry", registryStub());
        setField(invoke, "json", json);
        setField(invoke, "logger", proxyStub(Logger.class));
        setField(invoke, "permissionChecker", permissions);
        setField(invoke, "auditLogger", (AuditLogger) audits::add);
        invoke.init(Collections.singletonMap("qingzhou.instance", workDir.resolve("instance").toString()));

        OverviewAppHandler overview = new OverviewAppHandler();
        setField(overview, "permissionChecker", permissions);
        setField(overview, "logger", proxyStub(Logger.class));
        handlers().add(new IconAppHandler());
        handlers().add(overview);

        response = new CapturedResponse();
    }

    @AfterMethod(alwaysRun = true)
    public void tearDown() {
        if (workDir != null) deleteRecursively(workDir.toFile());
    }

    @Test
    public void icon_appLevelGate_noModelPermissionNoAudit() throws Exception {
        invoke.handle(request("/registry/invoke/inst1/app1/-/icon", null), response);

        Assert.assertEquals(response.status, 200);
        Assert.assertTrue(bodyText().contains("icon"), "图标应由中心从元数据应答");
        Assert.assertTrue(permissions.isAllowedCalls.isEmpty(), "系统约定请求不得走模型级校验");
        Assert.assertEquals(permissions.matchesRolesCalls, 1, "应只校验应用级角色");
        Assert.assertTrue(appInvocations.isEmpty(), "系统约定请求不进应用侧分发");
        Assert.assertTrue(audits.isEmpty(), "系统约定请求不写模型审计");
    }

    @Test
    public void iconForbidden_noModelAudit() throws Exception {
        permissions.appRolesAllowed = false;
        invoke.handle(request("/registry/invoke/inst1/app1/-/icon", null), response);

        Assert.assertEquals(response.status, 403);
        Assert.assertTrue(permissions.isAllowedCalls.isEmpty());
        Assert.assertTrue(audits.isEmpty(), "系统约定请求被拒也不写模型审计");
    }

    @Test
    public void overview_modelLevelGate_composesFromSources() throws Exception {
        invoke.handle(request("/registry/invoke/inst1/app1/ov1/overview", null), response);

        Assert.assertEquals(response.status, 200);
        Assert.assertTrue(permissions.isAllowedCalls.contains("ov1/overview"),
                "指向真实模型的中心自答请求入口必须走模型级校验");
        Assert.assertTrue(permissions.isAllowedCalls.contains("ov1/monitor"));
        Assert.assertTrue(permissions.isAllowedCalls.contains("src1/monitor"));
        Assert.assertEquals(permissions.matchesRolesCalls, 0, "不得降级为应用级豁免");
        Assert.assertFalse(appInvocations.contains("overview"), "概览不进应用侧分发");
        Assert.assertTrue(appInvocations.contains("monitor"), "数据来源应逐模型取监视");
        Assert.assertTrue(audits.isEmpty(), "概览属只读动作，成功不审计");

        Map<String, Object> data = dataOfBody();
        Map<?, ?> models = (Map<?, ?>) data.get("models");
        Assert.assertTrue(models.containsKey("ov1"));
        Assert.assertTrue(models.containsKey("src1"));
        Assert.assertTrue(((List<?>) data.get("denied")).isEmpty());
    }

    @Test
    public void overviewForbidden_writesModelAudit() throws Exception {
        permissions.deniedModels.add("ov1");
        invoke.handle(request("/registry/invoke/inst1/app1/ov1/overview", null), response);

        Assert.assertEquals(response.status, 403);
        Assert.assertTrue(appInvocations.isEmpty());
        Assert.assertEquals(audits.size(), 1, "真实模型请求被拒必须留审计痕迹");
    }

    @Test
    public void overviewDeniedSource_listedInDeniedNotInModels() throws Exception {
        permissions.deniedModels.add("src1");
        invoke.handle(request("/registry/invoke/inst1/app1/ov1/overview", null), response);

        Assert.assertEquals(response.status, 200);
        Map<String, Object> data = dataOfBody();
        Map<?, ?> models = (Map<?, ?>) data.get("models");
        Assert.assertTrue(models.containsKey("ov1"), "无权的来源模型不影响其他模型");
        Assert.assertFalse(models.containsKey("src1"));
        Assert.assertEquals(data.get("denied"), Collections.singletonList("src1"));
    }

    @Test
    public void normalRequest_gateDispatchAuditUnchanged() throws Exception {
        invoke.handle(request("/registry/invoke/inst1/app1/model1/add", null), response);

        Assert.assertEquals(response.status, 200);
        Assert.assertTrue(permissions.isAllowedCalls.contains("model1/add"));
        Assert.assertTrue(appInvocations.contains("add"));
        Assert.assertEquals(audits.size(), 1, "非只读动作成功应审计");
    }

    @Test
    public void streamingOverview_sameBehaviorAsAggregate() throws Throwable {
        HttpHandler.StreamHandler stream = invoke.multipartStreamHandler();
        stream.onBegin(request("/registry/invoke/inst1/app1/ov1/overview",
                "multipart/form-data; boundary=" + BOUNDARY), response);
        stream.onNext(("--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8));
        stream.onComplete();

        Assert.assertEquals(response.status, 200, "流式入口的概览也应由中心组合应答");
        Assert.assertTrue(permissions.isAllowedCalls.contains("ov1/overview"));
        Assert.assertFalse(appInvocations.contains("overview"));
        Assert.assertTrue(dataOfBody().containsKey("models"));
    }

    @Test
    public void pageableWithoutIdField_noPageCallEmptyRecords() throws Exception {
        app.models.add(model("noid1", new String[]{"monitor", "page"}, field("load", "ov1")));
        invoke.handle(request("/registry/invoke/inst1/app1/ov1/overview", null), response);

        Assert.assertEquals(response.status, 200);
        Assert.assertFalse(appInvocations.contains("page"), "无主键字段的模型不得发起无意义的翻页");
        Map<?, ?> models = (Map<?, ?>) dataOfBody().get("models");
        Assert.assertTrue(models.containsKey("noid1"), "模型仍出现在结果里，只是记录为空");
        Assert.assertTrue(((List<?>) ((Map<?, ?>) models.get("noid1")).get("records")).isEmpty());
    }

    @Test
    public void pageableRowsMissingIdColumn_skippedWithoutMonitor() throws Exception {
        Model page1 = model("page1", new String[]{"monitor", "page"}, field("load", "ov1"));
        page1.fields.add(idField("key"));
        app.models.add(page1);
        invoke.handle(request("/registry/invoke/inst1/app1/ov1/overview", null), response);

        Assert.assertEquals(response.status, 200);
        Assert.assertTrue(appInvocationTargets.contains("page1/page"), "有主键字段应正常翻页");
        Assert.assertFalse(appInvocationTargets.contains("page1/monitor"), "行缺主键列应逐行跳过，不取监视");
        Map<?, ?> models = (Map<?, ?>) dataOfBody().get("models");
        Assert.assertTrue(((List<?>) ((Map<?, ?>) models.get("page1")).get("records")).isEmpty());
    }

    @Test
    public void pageableWithId_rowsBecomeRecordsWithMonitorData() throws Exception {
        Model page2 = model("page2", new String[]{"monitor", "page"}, field("load", "ov1"));
        page2.fields.add(idField("key"));
        ModelField label = new ModelField();
        label.code = "label";
        label.list = true;
        page2.fields.add(label);
        app.models.add(page2);
        Map<String, String> row = new HashMap<>();
        row.put("key", "r1");
        row.put("label", "Row One");
        pageRows.put("page2", Collections.singletonList(row));

        invoke.handle(request("/registry/invoke/inst1/app1/ov1/overview", null), response);

        Assert.assertEquals(response.status, 200);
        Assert.assertTrue(appInvocationTargets.contains("page2/monitor"));
        Map<?, ?> models = (Map<?, ?>) dataOfBody().get("models");
        List<?> records = (List<?>) ((Map<?, ?>) models.get("page2")).get("records");
        Assert.assertEquals(records.size(), 1);
        Map<?, ?> record = (Map<?, ?>) records.get(0);
        Assert.assertEquals(record.get("id"), "r1");
        Assert.assertEquals(record.get("name"), "Row One", "记录名取第一个非主键的列表字段值");
        Assert.assertEquals(((Map<?, ?>) record.get("data")).get("load"), "7", "监视值只保留进入本概览的字段");
    }

    private static ModelField idField(String code) {
        ModelField field = new ModelField();
        field.code = code;
        field.id = true;
        return field;
    }

    // ------------------------------------------------------------------ 构造

    private Map<String, Object> dataOfBody() throws Exception {
        Map<?, ?> body = json.fromJson(bodyText(), Map.class);
        return (Map<String, Object>) body.get("data");
    }

    private String bodyText() {
        Assert.assertNotNull(response.body, "应已写出响应体");
        return new String(response.body, StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unchecked")
    private Set<BuiltinAppHandler> handlers() throws Exception {
        Field field = Invoke.class.getDeclaredField("builtinHandlers");
        field.setAccessible(true);
        return (Set<BuiltinAppHandler>) field.get(invoke);
    }

    private HttpRequest request(String path, String contentType) {
        return (HttpRequest) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{HttpRequest.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getPath": return path;
                        case "getMethod": return "POST";
                        case "getContentType": return contentType;
                        case "getParameters": return Collections.emptyMap();
                        case "getRoles": return new String[]{"admin"};
                        case "getPrincipal": return "tester";
                        case "getRemoteHost": return "127.0.0.1";
                        default: return method.getReturnType() == boolean.class ? Boolean.FALSE : null;
                    }
                });
    }

    private Registry registryStub() {
        AppMeta meta = new AppMeta();
        meta.setApp(app);

        AppStub appStub = (AppStub) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{AppStub.class}, (proxy, method, args) -> {
                    if ("getAppMeta".equals(method.getName())) return meta;
                    if ("invokeApp".equals(method.getName())) {
                        RequestImpl request = (RequestImpl) args[0];
                        appInvocations.add(request.getAction());
                        appInvocationTargets.add(request.getModel() + "/" + request.getAction());
                        if ("page".equals(request.getAction())) {
                            // 默认清单行不含主键列：模拟主键字段未标 list 或自定义 page 的行形状
                            request.getResponse().data(Collections.singletonMap("data",
                                    pageRows.getOrDefault(request.getModel(),
                                            Collections.singletonList(Collections.singletonMap("other", "x")))));
                            return null;
                        }
                        Map<String, String> data = new HashMap<>();
                        data.put("cpu", "42");
                        data.put("load", "7");
                        request.getResponse().data(data);
                        return null;
                    }
                    return null;
                });
        return (Registry) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{Registry.class}, (proxy, method, args) ->
                        "getAppStub".equals(method.getName()) ? appStub : null);
    }

    private static App baseApp() {
        App app = new App();
        app.roles = "*";
        app.iconBase64 = "aWNvbg==";
        app.models.add(model("ov1", new String[]{"monitor", "overview"}, field("cpu", null)));
        app.models.add(model("src1", new String[]{"monitor"}, field("load", "ov1")));
        app.models.add(model("model1", new String[]{"add"}, null));
        return app;
    }

    private static Model model(String code, String[] actions, ModelField monitorField) {
        Model model = new Model();
        model.code = code;
        for (String actionCode : actions) {
            ModelAction action = new ModelAction();
            action.code = actionCode;
            model.actions.add(action);
        }
        if (monitorField != null) model.fields.add(monitorField);
        return model;
    }

    // overviewOf 非空表示该监视字段标注进入对应概览
    private static ModelField field(String code, String overviewOf) {
        ModelField field = new ModelField();
        field.code = code;
        field.field_type = FieldType.monitor;
        if (overviewOf != null) field.overview = new String[]{overviewOf};
        return field;
    }

    private static final class RecordingPermissions implements PermissionChecker {
        final List<String> isAllowedCalls = new ArrayList<>();
        final Set<String> deniedModels = new HashSet<>();
        int matchesRolesCalls;
        boolean appRolesAllowed = true;

        @Override
        public boolean isAllowed(App targetApp, String targetModel, String targetAction, String[] userRoles) {
            isAllowedCalls.add(targetModel + "/" + targetAction);
            return !deniedModels.contains(targetModel);
        }

        @Override
        public boolean matchesRoles(String[] actual, String declaration) {
            matchesRolesCalls++;
            return appRolesAllowed;
        }
    }

    private static <T> T proxyStub(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(BuiltinDispatchTest.class.getClassLoader(),
                new Class<?>[]{type}, (proxy, method, args) ->
                        method.getReturnType() == boolean.class ? Boolean.FALSE : null));
    }

    private static Json newJson() {
        JsonImpl impl = new JsonImpl();
        impl.init();
        return impl;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteRecursively(child);
        file.delete();
    }

    private static final class CapturedResponse implements HttpResponse {
        private byte[] body;
        private int status = 200;

        @Override
        public HttpResponse status(int status) {
            this.status = status;
            return this;
        }

        @Override
        public HttpResponse header(String name, String value) {
            return this;
        }

        @Override
        public HttpResponse addHeader(String name, String value) {
            return this;
        }

        @Override
        public HttpResponse contentType(String value) {
            return this;
        }

        @Override
        public HttpResponse contentTypeJsonUtf8() {
            return this;
        }

        @Override
        public HttpResponse send(String bodyAsUtf8) {
            return send(bodyAsUtf8.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public HttpResponse send(byte[] body) {
            this.body = body;
            return this;
        }

        @Override
        public HttpResponse async() {
            return this;
        }

        @Override
        public void finish() {
        }

        @Override
        public void redirect(String url) {
        }
    }
}