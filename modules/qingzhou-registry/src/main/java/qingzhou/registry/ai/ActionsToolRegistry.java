package qingzhou.registry.ai;

import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceRegistration;
import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import qingzhou.ai.ToolInterceptor;
import qingzhou.ai.ToolService;
import qingzhou.dto.RequestImpl;
import qingzhou.dto.ResponseImpl;
import qingzhou.dto.meta.App;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.logger.audit.AuditEvent;
import qingzhou.logger.audit.AuditLogger;
import qingzhou.registry.AppStub;
import qingzhou.registry.Constants;
import qingzhou.registry.PermissionChecker;
import qingzhou.registry.Registry;
import qingzhou.registry.web.WebParameters;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

@Component(immediate = true)
public class ActionsToolRegistry {
    // 业务字段集合：写操作的字段清单依模型而定，无法静态声明，故收敛为一个 JSON 对象字符串参数
    private static final String DATA = "data";
    static final String TOOL_NAME_PREFIX = "qingzhou_action_";
    private static final String AI_REQUEST_PARAMETER_PAGE_NUM = "pageNum";

    @Reference
    private Registry registry;
    @Reference
    private Logger logger;
    @Reference
    private Json json;
    @Reference
    private PermissionChecker permissionChecker;
    @Reference
    private AuditLogger auditLogger;

    // 授权与执行由调用方在同一线程上先后触发（McpMethodInvoker、Utils 均先拦截后执行），执行侧据此取回认证主体
    private static final ThreadLocal<LlmToolContext> TOOL_CONTEXT = new ThreadLocal<>();

    private BundleContext bundleContext;
    private final List<ServiceRegistration> registrations = new ArrayList<>();

    @Activate
    public void init(ComponentContext context) {
        bundleContext = context.getBundleContext();

        AtomicInteger p = new AtomicInteger();
        Hashtable<String, String> sharedProperties = new Hashtable<>();
        sharedProperties.put(ToolService.PARAMETER_NAME + "." + p.incrementAndGet(), WebParameters.INSTANCE_ID);
        sharedProperties.put(ToolService.PARAMETER_DESCRIPTION + "." + p.get(), "应用所在的轻舟实例的 ID。每个应用都归属于一个轻舟实例，执行任何操作前必须先确定实例："
                + "用户给出 IP 或服务器时，先调用 " + InstanceListTool.NAME + " 按 host 匹配出 instanceId（本机实例的 ID 固定为 -）；"
                + "同一应用可能部署在多个实例上，用户未指明实例且存在多个候选时，先向用户确认，不得擅自挑选实例。");

        sharedProperties.put(ToolService.PARAMETER_NAME + "." + p.incrementAndGet(), WebParameters.APP_CODE);
        sharedProperties.put(ToolService.PARAMETER_DESCRIPTION + "." + p.get(), "应用的唯一编码，该编码仅在同一个轻舟实例下不会重复。"
                + "用户只给出应用名称时，先调用 " + AppListTool.NAME + " 查出 appCode 及其所属实例。");

        sharedProperties.put(ToolService.PARAMETER_NAME + "." + p.incrementAndGet(), WebParameters.MODEL_CODE);
        sharedProperties.put(ToolService.PARAMETER_DESCRIPTION + "." + p.get(), "模型的唯一编码，该编码在同一个应用内不会重复。"
                + "不确定编码时，先调用 " + AppInfoTool.NAME + " 查看应用的模型清单。");

        sharedProperties.put(ToolService.PARAMETER_NAME + "." + p.incrementAndGet(), WebParameters.DATA_ID);
        sharedProperties.put(ToolService.PARAMETER_DESCRIPTION + "." + p.get(), "模型内某条业务数据的唯一ID。如果当前调用的模型同时支持 list 和 show 两种动作，并且用户当前调用的动作不是 list（即为 show 或其他动作），那么此参数为必需参数；否则（即模型不同时具备这两种动作，或当前动作是 list），此参数为非必需参数。");
        sharedProperties.put(ToolService.PARAMETER_REQUIRED + "." + p.get(), "false");

        Map<String, String> tools = new HashMap<>();
        tools.put(Constants.ACTION_CODE_PAGE, "该接口返回某个应用模型的业务数据或资源的列表信息。列表数据分页返回，每次调用只返回一页，可通过 " + AI_REQUEST_PARAMETER_PAGE_NUM + " 指定页码。"
                + "如果返回内容以【分页提示】开头，说明列表共有多页，此时须遵守以下规则："
                + "1. 即使用户要求列出全部数据，也只查询这一页；用户指定页码前，不要查询其他页，也不要通过猜测编号、逐条调用其他工具等方式获取本页以外的数据。"
                + "2. 如实列出本页数据，禁止推测或编造其他页的内容；如果用户的问题涉及全部数据（如统计、排序、查找最大值），须说明结论仅基于本页。"
                + "3. 如果返回内容被截断，如实说明本页有部分数据未能显示，不要推测被截断的内容，也不要为补全而重复调用工具。"
                + "4. 回复末尾注明“第 X/Y 页”（最后一页注明“已是最后一页”），并提示用户可回复页码（如“第 2 页”或“下一页”）查看其他页；页码超出范围时，告知用户有效的页码范围。"
                + "5. 用户指定页码后，使用相同的参数并传入 " + AI_REQUEST_PARAMETER_PAGE_NUM + " 再次调用本工具。");
        tools.put(Constants.ACTION_CODE_SHOW, "该接口返回指定实例上指定应用的某模型或模型内某条业务数据/资源的详细信息。");
        tools.put(Constants.ACTION_CODE_MONITOR, "该接口返回指定实例上指定应用的某模型或模型内某条业务数据/资源的实时状态，"
                + "用于查看资源用量、检查系统健康、校验告警安全阈值等监控类问题。"
                + "调用前必须先限定实例，再确定应用与支持 monitor 动作的模型（可用 " + IfActionExistsTool.NAME + " 检查）；"
                + "用户要查看多个实例或多个应用的监控状态时，须按实例逐个调用后汇总回答，并说明各结果分别属于哪个实例（IP）。");

        tools.put(Constants.ACTION_CODE_NAMESPACE, "该接口将应用的模型切换到指定的业务域上。");
        tools.put(Constants.ACTION_CODE_CURRENT, "该接口返回应用当前使用的模型业务域。");

        tools.put(Constants.ACTION_CODE_ADD, "该接口在指定模型中新建一条业务数据，这是会影响真实数据的写操作。"
                + "调用前须先用获取模型详细信息的工具取得该模型的新增字段清单与校验规则，禁止凭常识猜测字段编码。"
                + DATA + " 为 JSON 对象字符串，形如 {\"字段编码\":\"值\"}，只提交清单内的字段，未提交的字段由后端取默认值；"
                + "多值字段用分隔符拼成一个字符串。"
                + "返回 success=true 表示新建成功；失败时返回内容会给出每个字段的错误原因，据其修正后可重试。");

        int addIndex = p.incrementAndGet();
        tools.forEach((actionCode, toolDescription) -> {
            Hashtable<String, String> properties = (Hashtable<String, String>) sharedProperties.clone();
            applyToolParameters(actionCode, addIndex, properties);
            properties.put(ToolService.TOOL_LABEL, InvokeActionSkill.TOOL_LABEL);
            properties.put(ToolService.TOOL_NAME, TOOL_NAME_PREFIX + actionCode);
            properties.put(ToolService.TOOL_DESCRIPTION, toolDescription);
            ToolService systemToolService = toolArgs -> ActionsToolRegistry.this.invokeActionTool(actionCode, toolArgs);
            registrations.add(bundleContext.registerService(ToolService.class, systemToolService, properties));
        });

        addToolInterceptor(tools.keySet());
    }

    @Deactivate
    public void destroy() {
        registrations.forEach(ServiceRegistration::unregister);
    }

    private void addToolInterceptor(Set<String> interceptActions) {
        registrations.add(bundleContext.registerService(ToolInterceptor.class, (toolName, toolArgs, c) -> {
            if (toolName.startsWith(TOOL_NAME_PREFIX)) {
                String actionCode = toolName.substring(TOOL_NAME_PREFIX.length());
                if (interceptActions.contains(actionCode)) {
                    TOOL_CONTEXT.remove(); // 先清上一次残留：授权后未执行的调用不得把上下文留给本次

                    String[] roles = c.getRoles();
                    AppStub appStub = retrieveAppStub(toolArgs);
                    String modelCode = (String) toolArgs.get(WebParameters.MODEL_CODE);
                    // 参数缺失/应用不存在时 fail-closed：拒绝执行而非放行，防止绕过权限模型；并给出可执行下一步供模型自纠
                    if (appStub == null || modelCode == null) {
                        return locateFailureHint(toolArgs);
                    }

                    boolean allowed = permissionChecker.isAllowed(appStub.getAppMeta().getApp(), modelCode, actionCode, roles);
                    if (allowed) {
                        TOOL_CONTEXT.set(new LlmToolContext(c.getPrincipal(), roles, c.getClientIp(), c.getUserAgent(), c.getTraceId()));
                        return null;
                    } else {
                        audit(c.getPrincipal(), actionCode, modelCode, (String) toolArgs.get(WebParameters.DATA_ID),
                                false, c.getClientIp(), c.getTraceId(), "forbidden", c.getUserAgent());
                        // 权限边界不可绕过：明确告知停止，避免模型反复换实例/换参数空试
                        return "操作执行失败：当前身份无权执行该操作（权限不足）。这是权限边界，重试或更换实例、应用、参数都无法绕过，请向用户说明缺少权限并停止。";
                    }
                }
            }
            return null;// 不拦截
        }, null));
    }

    private AppStub retrieveAppStub(Map<String, Object> toolArgs) {
        if (toolArgs == null) return null;
        String instanceId = (String) toolArgs.get(WebParameters.INSTANCE_ID);
        String appCode = (String) toolArgs.get(WebParameters.APP_CODE);
        String modelCode = (String) toolArgs.get(WebParameters.MODEL_CODE);
        if (instanceId == null || appCode == null || modelCode == null) return null;

        return registry.getAppStub(instanceId, appCode);
    }

    // 定位失败时按缺失项给出可执行的下一步，让模型自纠而非反复空试；调用方仍 fail-closed，不因此放行
    private String locateFailureHint(Map<String, Object> toolArgs) {
        String instanceId = (String) toolArgs.get(WebParameters.INSTANCE_ID);
        String appCode = (String) toolArgs.get(WebParameters.APP_CODE);
        String modelCode = (String) toolArgs.get(WebParameters.MODEL_CODE);
        if (instanceId == null) {
            return "操作执行失败：缺少 instanceId。请先用 " + InstanceListTool.NAME
                    + " 按用户给出的 IP/host 查出 instanceId（本机实例 ID 固定为 -），再重试。";
        }
        if (appCode == null) {
            return "操作执行失败：缺少 appCode。请先用 " + AppListTool.NAME
                    + " 按应用名称查出 appCode 及其所属实例，再重试。";
        }
        if (modelCode == null) {
            return "操作执行失败：缺少 modelCode。请先用 " + AppInfoTool.NAME
                    + " 查看该应用的模型清单取得 modelCode，再重试。";
        }
        // 参数齐全却定位不到：实例不存在，或该应用未在此实例登记
        return "操作执行失败：在实例 " + instanceId + " 上未找到应用 " + appCode + "。请用 " + InstanceListTool.NAME
                + " 核对 instanceId（或 IP），并用 " + InstanceAppsTool.NAME + " 核对该实例上登记的应用，确认归属后再重试。";
    }

    private String invokeActionTool(String actionCode, Map<String, Object> toolArgs) {
        // 只消费一次：先取值再清理
        LlmToolContext llmToolContext = TOOL_CONTEXT.get();
        TOOL_CONTEXT.remove();

        AppStub appStub = retrieveAppStub(toolArgs);
        if (appStub == null) return null;

        App app = appStub.getAppMeta().getApp();
        String instanceId = (String) toolArgs.get(WebParameters.INSTANCE_ID);
        String modelCode = (String) toolArgs.get(WebParameters.MODEL_CODE);

        RequestImpl request = new RequestImpl();
        request.setPrincipal(llmToolContext.principal);
        request.setRoles(llmToolContext.roles);
        request.setInstance(instanceId);
        request.setApp(app.code);
        request.setModel(modelCode);
        request.setAction(actionCode);
        String dataId = (String) toolArgs.get(WebParameters.DATA_ID);
        if (dataId != null) request.setId(dataId);

        String error = preInvoke(actionCode, toolArgs, request);
        if (error != null) return error;

        String detail = "instance=" + instanceId + ", app=" + app.code;
        try {
            appStub.invokeApp(request);
        } catch (Throwable e) {
            logger.error(e.getMessage(), e);
            // 不得吞成默认的 success=true：AI 会据此误判业务已写入成功
            request.getResponse().success(false).message("操作执行失败，请查看服务端日志");
            detail = "error=" + e.getClass().getSimpleName();
        }
        ResponseImpl response = request.getResponse();

        try {
            String result = json.toJson(response);
            String postInvokeMsg = postInvoke(actionCode, response);
            audit(llmToolContext.principal, actionCode, modelCode, dataId, response.isSuccess(),
                    llmToolContext.clientIp, llmToolContext.userAgent, llmToolContext.traceId, detail);
            return postInvokeMsg == null ? result : postInvokeMsg + "\n" + result;
        } catch (Exception e) {
            logger.error(e.getMessage(), e);
            audit(llmToolContext.principal, actionCode, modelCode, dataId, false,
                    llmToolContext.clientIp, llmToolContext.userAgent, llmToolContext.traceId, "serialize failed");
            return null;
        }
    }

    // 目标描述与 web 通道保持一致：model 或 model/id
    private void audit(String actor, String actionCode, String modelCode, String dataId, boolean success,
                       String clientIp, String traceId, String detail, String device) {
        if (Constants.READ_ONLY_ACTIONS.contains(actionCode)) return;
        String targetId = modelCode + (dataId == null || dataId.isEmpty() ? "" : "/" + dataId);
        auditLogger.record(AuditEvent.of(actor, actionCode, "model", targetId, success, clientIp, traceId, detail, device));
    }

    private void applyToolParameters(String actionCode, int index, Hashtable<String, String> properties) {
        if (Constants.ACTION_CODE_PAGE.equals(actionCode)) {
            properties.put(ToolService.PARAMETER_NAME + "." + index, AI_REQUEST_PARAMETER_PAGE_NUM);
            properties.put(ToolService.PARAMETER_DESCRIPTION + "." + index, "列表页码，从 1 开始，不传则为第 1 页。仅在用户指定要查看某一页时传入。");
            properties.put(ToolService.PARAMETER_REQUIRED + "." + index, "false");
        } else {
            if (isDataAction(actionCode)) {
                properties.put(ToolService.PARAMETER_NAME + "." + index, DATA);
                properties.put(ToolService.PARAMETER_DESCRIPTION + "." + index, "业务字段集合，JSON 对象字符串，键为字段编码、值为字符串，"
                        + "形如 {\"字段编码\":\"值\"}。字段编码与取值规则须先用获取模型详细信息的工具取得，不得凭猜测填写；"
                        + "只提交该动作允许的字段，多值字段用分隔符拼成一个字符串。");
                properties.put(ToolService.PARAMETER_REQUIRED + "." + index, "true");
            }
        }
    }

    // 返回错误信息，null 表示无错误
    private String preInvoke(String actionCode, Map<String, Object> toolArgs, RequestImpl request) {
        if (Constants.ACTION_CODE_PAGE.equals(actionCode)) {
            Object pageNum = toolArgs.get(AI_REQUEST_PARAMETER_PAGE_NUM);
            if (pageNum == null) return null;

            String value = pageNum instanceof Number ? String.valueOf(((Number) pageNum).intValue()) : pageNum.toString().trim();
            request.setParameter(Constants.WEB_REQUEST_PARAMETER_PAGE_NUM, value);
        } else {
            if (isDataAction(actionCode)) {
                Map<String, Object> data;
                try {
                    data = json.fromJson((String) toolArgs.get(DATA), Map.class);
                } catch (Exception e) {
                    return DATA + " 须为 JSON 对象字符串，形如 {\"字段编码\":\"值\"}";
                }
                if (data == null)
                    return DATA + " 须为 JSON 对象字符串，形如 {\"字段编码\":\"值\"}"; // JSON 字面量 null：解析成功但无可写字段
                for (Map.Entry<String, Object> entry : data.entrySet()) {
                    request.setParameter(entry.getKey(), stringify(entry.getValue()));
                }
            }
        }
        return null;
    }

    // 多值字段（multiselect、sortable 等）用分隔符拼接，模型常常直接给数组
    private static String stringify(Object value) {
        if (value == null) return "";
        if (!(value instanceof Collection)) return String.valueOf(value);

        StringBuilder joined = new StringBuilder();
        for (Object item : (Collection<?>) value) {
            if (joined.length() > 0) joined.append(",");
            joined.append(item);
        }
        return joined.toString();
    }

    private boolean isDataAction(String actionCode) {
        return Constants.ACTION_CODE_ADD.equals(actionCode) || Constants.ACTION_CODE_UPDATE.equals(actionCode);
    }

    // 返回附加信息
    private String postInvoke(String actionCode, ResponseImpl response) {
        if (Constants.ACTION_CODE_PAGE.equals(actionCode)) {
            return buildPagingHint(response);
        }
        return null;
    }

    private static String buildPagingHint(ResponseImpl response) {
        if (!response.isSuccess() || !(response.getData() instanceof Map)) return null;

        Map<?, ?> data = (Map<?, ?>) response.getData();
        Object pageNum = data.get(Constants.WEB_RESPONSE_PARAMETER_PAGE_NUM);
        Object pageSize = data.get(Constants.WEB_RESPONSE_PARAMETER_PAGE_SIZE);
        Object totalSize = data.get(Constants.WEB_RESPONSE_PARAMETER_TOTAL_SIZE);
        if (!(pageNum instanceof Number && pageSize instanceof Number && totalSize instanceof Number)) return null;

        return pagingHint(((Number) pageNum).intValue(), ((Number) pageSize).intValue(), ((Number) totalSize).intValue());
    }

    // 提示须尽量简短：它排在返回内容最前面，每多一个字符，末尾就少显示一个字符的数据；固定的翻页规则写在工具描述里
    private static String pagingHint(int pageNum, int pageSize, int totalSize) {
        if (pageSize <= 0 || totalSize <= 0) return null;

        int totalPages = (totalSize + pageSize - 1) / pageSize;
        if (pageNum > totalPages) {
            return String.format("【分页提示】请求的第 %d 页超出范围，有效页码为 1～%d（共 %d 条），本页无数据。", pageNum, totalPages, totalSize);
        }
        if (totalPages == 1) return null;

        String ending = pageNum == totalPages ? "已是最后一页。" : "用户指定页码前不要查询其他页。";
        return String.format("【分页提示】本次为第 %d 页，共 %d 页（每页 %d 条，共 %d 条），%s", pageNum, totalPages, pageSize, totalSize, ending);
    }

    static class LlmToolContext {
        final String principal;
        final String[] roles;
        final String clientIp;
        final String userAgent;
        final String traceId;

        LlmToolContext(String principal, String[] roles, String clientIp, String userAgent, String traceId) {
            this.principal = principal;
            this.roles = roles;
            this.clientIp = clientIp;
            this.userAgent = userAgent;
            this.traceId = traceId;
        }
    }
}
