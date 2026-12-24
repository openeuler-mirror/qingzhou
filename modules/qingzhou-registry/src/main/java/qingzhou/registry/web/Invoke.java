package qingzhou.registry.web;

import org.osgi.service.component.annotations.*;
import qingzhou.api.FieldType;
import qingzhou.api.InputType;
import qingzhou.common.ExpiredFileCleaner;
import qingzhou.common.Logs;
import qingzhou.dto.RequestImpl;
import qingzhou.dto.ResponseImpl;
import qingzhou.dto.meta.App;
import qingzhou.dto.meta.Model;
import qingzhou.dto.meta.ModelAction;
import qingzhou.dto.meta.ModelField;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.logger.audit.AuditEvent;
import qingzhou.logger.audit.AuditLogger;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;
import qingzhou.registry.AppStub;
import qingzhou.registry.Constants;
import qingzhou.registry.PermissionChecker;
import qingzhou.registry.Registry;
import qingzhou.registry.impl.builtin.BuiltinAppHandler;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

@Component(configurationPid = "qingzhou-registry", configurationPolicy = ConfigurationPolicy.REQUIRE,
        property = {HttpHandler.HANDLE_PATH + "=/invoke", HttpHandler.HANDLE_METHODS + "=POST",
                MetricProvider.PROVIDER_ID + "=" + Constants.METRIC_PROVIDER_ID},
        service = {HttpHandler.class, Invoke.class, MetricProvider.class})
public class Invoke implements HttpHandler, MetricProvider {
    public static final String UPLOAD_TEMP_NAME = "qingzhou-upload";
    private static final String PATH_PREFIX = "/registry/invoke/"; // HANDLE_PATH=/invoke 加上 qingzhou-registry 的 bundle 前缀
    // 运行期惰性清理：上传中断残留的临时文件超过该时限即删除，防止反复失败积压占盘（agent 侧同策略）
    private static final long TEMP_FILE_TTL_MILLIS = 24L * 60 * 60 * 1000;
    // 参数表上限：单个请求体可解析出百万级小参数（每条目数十字节开销），须限数量与单值长度
    private static final int MAX_PARAMETERS = 1000;
    private static final int MAX_PARAMETER_CHARS = 1024 * 1024;
    // 概览组合取多条记录模型的清单：单页条数与内置列表动作的单页上限一致，总页数设上限防止异常数据下无限翻页
    private static final int OVERVIEW_PAGE_SIZE = 100;
    private static final int MAX_OVERVIEW_PAGES = 1000;

    @Reference
    private Registry registry;
    @Reference
    private Json json;
    @Reference
    private Logger logger;
    @Reference
    private PermissionChecker permissionChecker;
    @Reference
    private AuditLogger auditLogger;
    // 系统内置请求的处理能力由各实现自注册：新增同类请求无需改动本类
    @Reference(policy = ReferencePolicy.DYNAMIC, cardinality = ReferenceCardinality.MULTIPLE)
    private final Set<BuiltinAppHandler> builtinHandlers = ConcurrentHashMap.newKeySet();

    private File uploadBase;
    // 拒绝与清理口径：上传残留只在惰性清理时下降，积压速率必须可见
    private final AtomicLong forbidden = new AtomicLong();
    private final AtomicLong oversizedParameters = new AtomicLong();
    private final AtomicLong malformedBody = new AtomicLong();
    private final AtomicLong expiredCleaned = new AtomicLong();

    @Activate
    public void init(Map<String, String> config) {
        // 统一为绝对规范路径：qingzhou.instance 可能是相对路径（QingzhouMain 直读启动参数），
        // 而解析器按临时文件的绝对路径判定归属，基准不一致会让收尾清理静默失效
        uploadBase = Paths.get(config.get("qingzhou.instance"), "temp", UPLOAD_TEMP_NAME)
                .toAbsolutePath().normalize().toFile();
        cleanExpired(); // 只清过期残留：配置刷新重激活不得删除在途上传
    }

    /**
     * 上传残留与拒绝口径：临时目录里的文件只在惰性清理时消失，只增不减即磁盘累积。
     */
    @Override
    public Set<Metric> collectMetrics() {
        Set<Metric> metrics = new HashSet<>();
        metrics.add(Metric.of("invoke_temp_files", tempFileCount(), Metric.Type.GAUGE));
        metrics.add(Metric.of("invoke_expired_cleaned_total", expiredCleaned.get(), Metric.Type.COUNTER));
        metrics.add(Metric.of("invoke_rejected_total", forbidden.get(), Metric.Type.COUNTER,
                Collections.singletonMap("reason", "forbidden")));
        metrics.add(Metric.of("invoke_rejected_total", oversizedParameters.get(), Metric.Type.COUNTER,
                Collections.singletonMap("reason", "parameters")));
        metrics.add(Metric.of("invoke_rejected_total", malformedBody.get(), Metric.Type.COUNTER,
                Collections.singletonMap("reason", "body")));
        return metrics;
    }

    // 抓取期概览目录：只读文件名，不打开内容
    private int tempFileCount() {
        File[] children = uploadBase.listFiles();
        return children == null ? 0 : children.length;
    }

    private void cleanExpired() {
        ExpiredFileCleaner.cleanExpired(uploadBase, TEMP_FILE_TTL_MILLIS, file -> expiredCleaned.incrementAndGet());
    }

    @Override
    public void handle(HttpRequest httpRequest, HttpResponse httpResponse) {
        cleanExpired();

        Prepared prepared = prepare(httpRequest, httpResponse);
        if (prepared == null) return;

        if (handleBuiltin(prepared.app, prepared.request)) { // 系统内置请求不进应用侧分发，也不写模型审计
            sendResponse(prepared.request, httpResponse);
            return;
        }
        if (composeOverview(prepared.app, prepared.request)) { // 概览由注册中心组合各模型数据，各模型权限已逐个校验
            sendResponse(prepared.request, httpResponse);
            return;
        }

        boolean audited = isAuditable(prepared.request);
        try {
            if (!parseBodyParameters(httpRequest, prepared.request)) {
                httpResponse.status(400); // 参数规模超限：明确拒绝，不让参数表把内存撑爆
                return;
            }
            prepared.app.invokeApp(prepared.request);
        } catch (Throwable e) {
            if (audited) audit(prepared.request, false, "error=" + e.getClass().getSimpleName(), httpRequest);
            logger.error("http invoke failed", e);
            httpResponse.status(500);
            return;
        }

        if (audited) audit(prepared.request, true,
                "instance=" + prepared.request.getInstance() + ", app=" + prepared.request.getApp(), httpRequest);
        sendResponse(prepared.request, httpResponse);
    }

    // 与 handleBuiltin 同一匹配规则：拒绝分支据此跳过模型审计
    private boolean isBuiltinRequest(RequestImpl request) {
        return findBuiltinAppHandler(request.getModel(), request.getAction()) != null;
    }

    // 聚合与流式两条入口共用：命中内置请求即由处理器直接填响应
    private boolean handleBuiltin(AppStub app, RequestImpl request) {
        BuiltinAppHandler builtin = findBuiltinAppHandler(request.getModel(), request.getAction());
        if (builtin == null) return false;
        builtin.handle(app, request);
        return true;
    }

    // 匹配规则只此一处：分派与权限豁免都以此为准，避免两边判定漂移
    private BuiltinAppHandler findBuiltinAppHandler(String modelCode, String actionCode) {
        for (BuiltinAppHandler handler : builtinHandlers) {
            if (handler.modelCode().equals(modelCode) && handler.actionCode().equals(actionCode)) return handler;
        }
        return null;
    }

    // 只审计非只读动作：自定义动作无法判定读写，按写操作保守处理。系统内置请求在 handle 中已提前返回
    private static boolean isAuditable(RequestImpl request) {
        return !Constants.READ_ONLY_ACTIONS.contains(request.getAction());
    }

    // 概览不进应用侧分发：按字段标注找出进入这个概览的模型，逐个按该模型自己的 monitor / page 角色校验后取数，
    // 一次返回「模型 → 记录 → 字段值」。无权的模型与取数失败的模型不返回，不影响其他模型
    private boolean composeOverview(AppStub appStub, RequestImpl request) {
        if (!Constants.ACTION_CODE_OVERVIEW.equals(request.getAction())) return false;

        App app = appStub.getAppMeta().getApp();
        String overviewCode = request.getModel();
        String[] roles = request.getRoles();
        Map<String, Object> models = new LinkedHashMap<>();
        List<String> denied = new ArrayList<>();
        for (Model model : app.models) {
            Set<String> fieldCodes = overviewFieldCodes(model, overviewCode);
            // 没有监视动作的模型没有数据来源，标注了也取不到数
            if (fieldCodes.isEmpty() || !hasAction(model, Constants.ACTION_CODE_MONITOR)) continue;
            if (!permissionChecker.isAllowed(app, model.code, Constants.ACTION_CODE_MONITOR, roles)) {
                denied.add(model.code);
                continue;
            }
            // 多条记录模型要先能列出清单才能逐条取监视
            boolean pageable = hasAction(model, Constants.ACTION_CODE_PAGE);
            if (pageable && !permissionChecker.isAllowed(app, model.code, Constants.ACTION_CODE_PAGE, roles)) {
                denied.add(model.code);
                continue;
            }

            // 概览模型自己的监视沿用概览请求的行 id（路径或参数），统计窗口之类的参数才能传到它自己的监视
            String ownId = model.code.equals(overviewCode) ? request.getId() : null;
            if (model.code.equals(overviewCode) && ownId == null) ownId = request.getParameter("id");
            List<Map<String, Object>> records = new ArrayList<>();
            try {
                if (pageable) {
                    String idCode = idFieldCode(model);
                    for (Map<String, String> row : listAll(appStub, request, model)) {
                        String id = idCode == null ? null : row.get(idCode);
                        if (id == null) continue;
                        Map<String, String> data = invokeMonitor(appStub, request, model.code, id);
                        if (data != null) records.add(overviewRecord(model, row, id, data, fieldCodes));
                    }
                } else {
                    Map<String, String> data = invokeMonitor(appStub, request, model.code, ownId);
                    if (data != null) records.add(overviewRecord(model, null, null, data, fieldCodes));
                }
            } catch (Throwable e) {
                logger.warn("overview model failed, model: " + model.code, e);
                continue;
            }
            models.put(model.code, Collections.singletonMap("records", records));
        }
        // denied：当前用户无权访问的模型，前端据此不显示也不提示加载失败；取数失败的模型两边都不在
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("models", models);
        result.put("denied", denied);
        request.getResponse().data(result);
        return true;
    }

    // 概览模型自己的监视字段始终显示在自己的概览页；其他模型只取标注了该概览的监视字段
    private static Set<String> overviewFieldCodes(Model model, String overviewCode) {
        Set<String> codes = new LinkedHashSet<>();
        model.fields.forEach(field -> {
            if (field.field_type != FieldType.monitor) return;
            if (model.code.equals(overviewCode) || Arrays.asList(field.overview).contains(overviewCode)) codes.add(field.code);
        });
        return codes;
    }

    private static boolean hasAction(Model model, String actionCode) {
        for (ModelAction action : model.actions) {
            if (action.code.equals(actionCode)) return true;
        }
        return false;
    }

    private static String idFieldCode(Model model) {
        for (ModelField field : model.fields) {
            if (field.id) return field.code;
        }
        return null;
    }

    // 多条记录模型按页取到不满一页为止；单页上限与应用内置列表动作一致
    private List<Map<String, String>> listAll(AppStub appStub, RequestImpl source, Model model) throws Throwable {
        List<Map<String, String>> rows = new ArrayList<>();
        for (int pageNum = 1; pageNum <= MAX_OVERVIEW_PAGES; pageNum++) {
            RequestImpl request = subRequest(source, model.code, Constants.ACTION_CODE_PAGE, null);
            request.setParameter(Constants.WEB_REQUEST_PARAMETER_PAGE_NUM, String.valueOf(pageNum));
            request.setParameter(Constants.WEB_REQUEST_PARAMETER_PAGE_SIZE, String.valueOf(OVERVIEW_PAGE_SIZE));
            appStub.invokeApp(request);
            Object data = request.getResponse().getData();
            List<Map<String, String>> page = data instanceof Map ? (List<Map<String, String>>) ((Map<?, ?>) data).get("data") : null;
            if (page == null || page.isEmpty()) break;
            rows.addAll(page);
            if (page.size() < OVERVIEW_PAGE_SIZE) break;
        }
        return rows;
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> invokeMonitor(AppStub appStub, RequestImpl source, String modelCode, String id) throws Throwable {
        RequestImpl request = subRequest(source, modelCode, Constants.ACTION_CODE_MONITOR, id);
        appStub.invokeApp(request);
        Object data = request.getResponse().getData();
        return data instanceof Map ? (Map<String, String>) data : null;
    }

    // 子请求沿用当前用户与实例：应用侧据此按与单独请求相同的方式返回数据
    private static RequestImpl subRequest(RequestImpl source, String modelCode, String actionCode, String id) {
        RequestImpl request = new RequestImpl();
        request.setPrincipal(source.getPrincipal());
        request.setRoles(source.getRoles());
        request.setInstance(source.getInstance());
        request.setApp(source.getApp());
        request.setModel(modelCode);
        request.setAction(actionCode);
        request.setId(id);
        return request;
    }

    // 记录名取清单里的 name 字段，没有则取第一个非主键的列表字段，再没有则用主键
    private static Map<String, Object> overviewRecord(Model model, Map<String, String> row, String id,
                                                      Map<String, String> data, Set<String> fieldCodes) {
        Map<String, Object> record = new LinkedHashMap<>();
        Map<String, String> values = new LinkedHashMap<>();
        fieldCodes.forEach(code -> {
            String value = data.get(code);
            if (value != null) values.put(code, value);
        });
        if (row != null) {
            record.put("id", id);
            record.put("name", recordName(model, row, id));
        }
        record.put("data", values);
        return record;
    }

    private static String recordName(Model model, Map<String, String> row, String id) {
        for (ModelField field : model.fields) {
            if (field.list && !field.id && row.get(field.code) != null) return row.get(field.code);
        }
        return id;
    }

    private void audit(RequestImpl request, boolean success, String detail, HttpRequest httpRequest) {
        String targetId = request.getModel() + (request.getId() == null ? "" : "/" + request.getId());
        if (request.getAction().equals(Constants.ACTION_CODE_DELETE)) {
            String ids = request.getParameter(Constants.REQUEST_PARAMETER_IDS);
            boolean hasBatch = ids != null && !ids.isEmpty();
            if (hasBatch) {
                targetId = targetId + "(" + ids + ")";
            }
        }
        auditLogger.record(AuditEvent.of(httpRequest.getPrincipal(), request.getAction(), "model", targetId,
                success, httpRequest.getRemoteHost(), httpRequest.getTraceId(), detail,
                httpRequest.getHeader("User-Agent")));
    }

    // 聚合与流式共用的请求准备：校验路由/应用/权限；错误分支须提前收尾，流式链路不能等到 onComplete
    private Prepared prepare(HttpRequest httpRequest, HttpResponse httpResponse) {
        RequestImpl request = buildRequest(httpRequest);
        if (request == null) {
            httpResponse.status(400).finish();
            return null;
        }

        AppStub app = registry.getAppStub(request.getInstance(), request.getApp());
        if (app == null) {
            httpResponse.status(400).finish();
            return null;
        }

        return permissionForbidReq(httpRequest, httpResponse, app, request) ? null : new Prepared(request, app);
    }

    private static final class Prepared {
        final RequestImpl request;
        final AppStub app;

        Prepared(RequestImpl request, AppStub app) {
            this.request = request;
            this.app = app;
        }
    }

    private boolean permissionForbidReq(HttpRequest httpRequest, HttpResponse httpResponse, AppStub appStub, RequestImpl request) {
        String[] roles = httpRequest.getRoles();
        App app = appStub.getAppMeta().getApp();
        // 内置请求仅校验应用级角色：其 model 段属系统约定（如 "-"）、不在应用元数据中，无法走模型级鉴权；
        // 是否内置只按已注册处理器判定，与分派同一匹配规则，避免两处判定漂移
        boolean builtinRequest = isBuiltinRequest(request);
        boolean allowed = builtinRequest
                ? permissionChecker.matchesRoles(roles, app == null ? null : app.roles)
                : permissionChecker.isAllowed(app, request.getModel(), request.getAction(), roles);
        if (allowed) {
            return false;
        } else {
            forbidden.incrementAndGet();
            logger.warn("forbidden: app=" + Logs.sanitize(request.getApp())
                    + ", model=" + Logs.sanitize(request.getModel())
                    + ", action=" + Logs.sanitize(request.getAction())
                    + ", user=" + Logs.sanitize(httpRequest.getPrincipal())
                    + ", host=" + Logs.sanitize(httpRequest.getRemoteHost()));
            if (!builtinRequest) audit(request, false, "forbidden", httpRequest); // 内置请求不写模型审计
            httpResponse.status(403).send("Forbidden").finish();
            return true;
        }
    }

    private RequestImpl buildRequest(HttpRequest httpRequest) {
        String requestPath = httpRequest.getPath();
        if (!requestPath.startsWith(PATH_PREFIX)) return null;

        // 过滤空段：形如 // 的双斜杠不应产生空的 instance/app 段
        String[] rest = Arrays.stream(requestPath.substring(PATH_PREFIX.length()).split("/"))
                .filter(segment -> !segment.isEmpty()).toArray(String[]::new);

        int restMinDepth = 4; // instance/app/model/action（id 为可选的第 5 段，不参与深度约束）
        if (rest.length < restMinDepth)
            return null;

        RequestImpl request = new RequestImpl();
        request.setPrincipal(httpRequest.getPrincipal());
        request.setRoles(httpRequest.getRoles());
        request.setInstance(rest[0]);
        request.setApp(rest[1]);
        request.setModel(rest[2]);
        request.setAction(rest[3]);
        if (rest.length > 4) {
            request.setId(rest[4]);
        }

        // 添加 URL 里的参数：超长参数明确拒绝，静默丢弃会让业务在缺参状态下继续执行
        for (Map.Entry<String, List<String>> entry : httpRequest.getParameters().entrySet()) {
            List<String> values = entry.getValue(); // 畸形参数表可能产生空值列表
            if (values == null || values.isEmpty()) continue;
            String value = values.get(0);
            if (value.length() > MAX_PARAMETER_CHARS) {
                oversizedParameters.incrementAndGet();
                logger.warn("invoke parameter too long, rejected: " + Logs.sanitize(entry.getKey()));
                return null;
            }
            request.setParameter(entry.getKey(), value);
        }
        return request;
    }

    // 添加 POST 请求体里的参数；返回 false 表示参数规模超出上限
    private boolean parseBodyParameters(HttpRequest httpRequest, RequestImpl request) {
        if (!"POST".equalsIgnoreCase(httpRequest.getMethod())) return true;
        if (httpRequest.getContentType() == null) return true;
        if (httpRequest.getBody() == null) return true;
        if (httpRequest.getBody().length == 0) return true;

        // JSON 参数
        if (httpRequest.getContentType().contains("application/json")) {
            try {
                Object parsed = json.fromJson(
                        new String(httpRequest.getBody(), StandardCharsets.UTF_8), Object.class);
                if (parsed instanceof Map) {
                    Map<String, String> parameters = request.getParameters();
                    for (Map.Entry<?, ?> entry : ((Map<?, ?>) parsed).entrySet()) {
                        String value = entry.getValue() != null ? String.valueOf(entry.getValue()) : "";
                        if (parameters.size() >= MAX_PARAMETERS || value.length() > MAX_PARAMETER_CHARS) {
                            oversizedParameters.incrementAndGet();
                            logger.warn("invoke parameters exceed quota, rejected: instance="
                                    + Logs.sanitize(request.getInstance())
                                    + ", app=" + Logs.sanitize(request.getApp()));
                            return false;
                        }
                        request.setParameter(String.valueOf(entry.getKey()), value);
                    }
                }
            } catch (Exception e) {
                // 体被声明为 JSON 却解析失败：不得用残缺参数继续调用业务
                malformedBody.incrementAndGet();
                logger.warn("failed to parse json body: " + e.getClass().getSimpleName()
                        + ", body length=" + httpRequest.getBody().length);
                return false;
            }
        }
        return true;
    }

    private void sendResponse(RequestImpl request, HttpResponse httpResponse) {
        ResponseImpl response = request.getResponse();
        if (!response.isActionInvoked()
                && response.getData() == null
                && response.getMsg() == null) {
            httpResponse.status(404);
            return;
        }

        Map<String, Object> result = new HashMap<>();
        result.put("success", response.isSuccess());
        if (response.getData() != null) {
            result.put("data", response.getData());
        }
        if (response.getMsg() != null) {
            result.put("msg", response.getMsg());
            result.put("msgLevel", response.getMsgLevel());
        }
        if (response.getContentType() != null) {
            result.put("contentType", response.getContentType()); // 弹出层使用这个类型：ModelAction.popup
        }
        // 状态码与响应头来自远端 agent：非法值在 HttpResponse 侧抛 IAE，须与序列化失败同分支收尾
        try {
            if (response.getStatus() > 0) {
                httpResponse.status(response.getStatus());
            }
            response.getHeaders().forEach((name, value) -> {
                if (isPassthroughHeader(name)) httpResponse.header(name, value);
            });

            if (response.getContentType() != null) {
                httpResponse.contentType(response.getContentType());
            } else {
                httpResponse.contentTypeJsonUtf8();
            }
            String json = this.json.toJson(result);
            httpResponse.send(json);
        } catch (Exception e) {
            logger.error("failed to serialize invoke response", e);
            httpResponse.status(500);
        }
    }

    @Override
    public StreamHandler multipartStreamHandler() {
        return new StreamHandlerImpl();
    }

    // RFC 2046：boundary 为 1~70 个可打印字符，不含空白、引号与反斜杠
    private static boolean isValidBoundary(String boundary) {
        if (boundary == null || boundary.isEmpty() || boundary.length() > 70) return false;
        for (int i = 0; i < boundary.length(); i++) {
            char c = boundary.charAt(i);
            if (c <= 0x20 || c > 0x7E || c == '"' || c == '\\') return false;
        }
        return true;
    }

    // 远端响应头透传前须剔除危险/中心专有头，其余（含应用自定义头）放行：
    // Response.header() 契约允许应用设任意头，白名单会静默丢弃非 X- 自定义头、破坏扩展性，
    // 故用黑名单只堵已知危险集——分帧、会话凭据、跨域策略、重定向、中心安全头与缓存策略。
    // content-type 由下方显式设置；安全头与 no-store 缓存策略归中心所有，远端不得覆盖。
    private static final Set<String> BLOCKED_PASSTHROUGH_HEADERS = new HashSet<>(Arrays.asList(
            // 分帧 / hop-by-hop
            "content-length", "transfer-encoding", "connection", "keep-alive", "trailer", "upgrade",
            // 中心显式设置
            "content-type",
            // 会话凭据
            "set-cookie", "set-cookie2",
            // 跨域策略
            "access-control-allow-origin", "access-control-allow-credentials", "access-control-allow-methods",
            "access-control-allow-headers", "access-control-expose-headers", "access-control-max-age",
            // 重定向
            "location", "refresh",
            // 中心安全头
            "content-security-policy", "content-security-policy-report-only",
            "x-frame-options", "x-content-type-options", "x-xss-protection", "x-permitted-cross-domain-policies",
            "strict-transport-security", "cross-origin-opener-policy", "cross-origin-resource-policy",
            "cross-origin-embedder-policy", "permissions-policy", "referrer-policy", "expect-ct",
            // 缓存策略（中心对认证数据下发 no-store）
            "cache-control", "pragma", "expires",
            // 认证挑战
            "www-authenticate", "proxy-authenticate"));

    private static boolean isPassthroughHeader(String name) {
        return name != null && !BLOCKED_PASSTHROUGH_HEADERS.contains(name.toLowerCase(Locale.ROOT));
    }

    private class StreamHandlerImpl implements StreamHandler {
        HttpResponse httpResponse;

        RequestImpl request;
        AppStub app;

        MultipartStreamParser parser;
        Set<String> fileFields;

        @Override
        public void onBegin(HttpRequest httpRequest, HttpResponse httpResponse) {
            this.httpResponse = httpResponse;

            Prepared prepared = prepare(httpRequest, httpResponse);
            if (prepared == null) return;

            request = prepared.request;
            app = prepared.app;

            String boundary = null;
            String contentType = httpRequest.getContentType();
            if (contentType != null) {
                for (String part : contentType.split(";")) {
                    part = part.trim();
                    if (part.startsWith("boundary=")) {
                        boundary = part.substring(9).replace("\"", "");
                    }
                }
            }
            if (!isValidBoundary(boundary)) { // 空/超长/含空白与控制字符的分隔符会破坏解析
                httpResponse.status(400).finish();
                return;
            }

            this.parser = new MultipartStreamParser(
                    boundary, uploadBase,
                    fieldName -> isUploadField(request, fieldName)
            );
        }

        @Override
        public void onNext(byte[] data) throws Throwable {
            if (parser == null) return;
            try {
                parser.feed(data, false);
            } catch (MultipartStreamParser.MalformedException e) {
                // 畸形请求先以 400 收尾：框架错误分支见已提交即跳过 ERROR 堆栈，避免被畸形请求刷日志
                httpResponse.status(400).finish();
                throw e;
            }
        }

        @Override
        public void onComplete() {
            if (parser == null) return; // onBegin 已对无效请求写过 400/403，不重复响应

            try {
                parser.feed(new byte[0], true);
                applyParserResults(parser, request);
                if (!handleBuiltin(app, request)) app.invokeApp(request); // 流式入口与聚合入口共用内置请求分派
            } catch (MultipartStreamParser.MalformedException e) {
                logger.warn("malformed multipart body: " + Logs.sanitize(e.getMessage()));
                httpResponse.status(400);
                return;
            } catch (Throwable e) {
                logger.error("multipart invoke failed", e);
                httpResponse.status(500);
                return;
            } finally {
                parser.close();
            }

            sendResponse(request, httpResponse);
        }

        @Override
        public void onError(Throwable t) {
            if (parser != null) {
                parser.close();
            }
        }

        // 文件字段集按请求算一次：分片解析会逐片回调，不能每片都全量遍历模型字段
        boolean isUploadField(RequestImpl request, String fieldName) {
            if (fileFields == null) {
                fileFields = new HashSet<>();
                for (Model model : app.getAppMeta().getApp().models) {
                    if (!model.code.equals(request.getModel())) continue;
                    for (ModelField field : model.fields) {
                        if (field.input_type == InputType.file) fileFields.add(field.code);
                    }
                }
            }
            return fileFields.contains(fieldName);
        }

        void applyParserResults(MultipartStreamParser parser, RequestImpl request) {
            parser.getParameters().forEach(request::setParameter);
            Map<String, List<String>> uploadFileMap = parser.getUploadFileMap();
            for (Map.Entry<String, List<String>> entry : uploadFileMap.entrySet()) {
                String fieldName = entry.getKey();
                List<String> paths = entry.getValue();
                String existingText = request.getParameter(fieldName);
                StringBuilder combined = new StringBuilder();
                if (existingText != null && !existingText.isEmpty()) {
                    combined.append(existingText.trim());
                }
                for (String path : paths) {
                    if (combined.length() > 0) combined.append(Constants.REMOTE_UPLOAD_MULTIPLE_FILE_SP);
                    combined.append(path);
                }
                request.setParameter(fieldName, combined.toString());
            }
            request.getUploadFileFields().addAll(parser.getUploadFileFields());
        }
    }
}
