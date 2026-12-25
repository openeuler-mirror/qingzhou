package qingzhou.registry.impl.builtin;

import java.util.*;
import java.util.stream.Collectors;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.api.FieldType;
import qingzhou.dto.RequestImpl;
import qingzhou.dto.meta.App;
import qingzhou.dto.meta.Model;
import qingzhou.logger.Logger;
import qingzhou.registry.*;

/**
 * 概览组合：平台实现的模型动作。按字段标注找出进入这个概览的模型，逐个按该模型自己的 monitor / page
 * 角色校验后取数，一次返回「模型 → 记录 → 字段值」。无权的模型与取数失败的模型不返回，不影响其他模型。
 *
 * <p>概览模型是元数据中声明的真实模型（modelBacked=true）：入口仍走模型级 fail-closed 校验，
 * 这里对各来源模型的逐个校验是数据来源侧的第二道闸门，两者不可互替。</p>
 */
@Component
public class OverviewAppHandler implements BuiltinAppHandler {
    // 概览组合取多条记录模型的清单：单页条数与内置列表动作的单页上限一致，总页数设上限防止异常数据下无限翻页
    private static final int OVERVIEW_PAGE_SIZE = 100;
    private static final int MAX_OVERVIEW_PAGES = 1000;

    @Reference
    private PermissionChecker permissionChecker;
    @Reference
    private Logger logger;

    // 概览动作匹配任意模型：概览模型由应用元数据定义，不是固定模型码
    @Override
    public boolean matches(String modelCode, String actionCode) {
        return Constants.ACTION_CODE_OVERVIEW.equals(actionCode);
    }

    @Override
    public boolean modelBacked() {
        return true;
    }

    @Override
    public void handle(AppStub appStub, RequestImpl request) {
        App app = appStub.getAppMeta().getApp();
        String[] roles = request.getRoles();
        Map<String, Object> models = new LinkedHashMap<>();
        List<String> denied = new ArrayList<>();
        for (Model model : app.models) {
            Set<String> fieldCodes = overviewFieldCodes(model, request.getModel());
            // 没有监视动作的模型没有数据来源，标注了也取不到数
            if (fieldCodes.isEmpty() || !hasAction(model, Constants.ACTION_CODE_MONITOR)) continue;
            boolean pageable = hasAction(model, Constants.ACTION_CODE_PAGE);
            if (!sourceAllowed(app, model, pageable, roles)) {
                denied.add(model.code);
                continue;
            }
            try {
                models.put(model.code, Collections.singletonMap("records",
                        recordsOf(appStub, request, model, pageable, fieldCodes)));
            } catch (Throwable e) {
                logger.warn("overview model failed, model: " + model.code, e);
            }
        }
        // denied：当前用户无权访问的模型，前端据此不显示也不提示加载失败；取数失败的模型两边都不在
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("models", models);
        result.put("denied", denied);
        request.getResponse().data(result);
    }

    // 数据来源侧闸门：监视必须放行；多条记录模型还要能列出清单（page）才能逐条取监视
    private boolean sourceAllowed(App app, Model model, boolean pageable, String[] roles) {
        return permissionChecker.isAllowed(app, model.code, Constants.ACTION_CODE_MONITOR, roles)
                && (!pageable || permissionChecker.isAllowed(app, model.code, Constants.ACTION_CODE_PAGE, roles));
    }

    private List<Map<String, Object>> recordsOf(AppStub appStub, RequestImpl request, Model model,
                                                boolean pageable, Set<String> fieldCodes) throws Throwable {
        List<Map<String, Object>> records = new ArrayList<>();
        if (pageable) {
            String idCode = idFieldCode(model);
            for (Map<String, String> row : listAll(appStub, request, model)) {
                String id = idCode == null ? null : row.get(idCode);
                if (id == null) continue;
                Map<String, String> data = invokeMonitor(appStub, request, model.code, id);
                if (data != null) records.add(overviewRecord(model, row, id, data, fieldCodes));
            }
            return records;
        }
        // 概览模型自己的监视沿用概览请求的行 id（路径或参数），统计窗口之类的参数才能传到它自己的监视
        String ownId = null;
        if (model.code.equals(request.getModel())) {
            ownId = request.getId() != null ? request.getId() : request.getParameter("id");
        }
        Map<String, String> data = invokeMonitor(appStub, request, model.code, ownId);
        if (data != null) records.add(overviewRecord(model, null, null, data, fieldCodes));
        return records;
    }

    // 概览模型自己的监视字段始终显示在自己的概览页；其他模型只取标注了该概览的监视字段
    private static Set<String> overviewFieldCodes(Model model, String overviewCode) {
        return model.fields.stream()
                .filter(field -> field.field_type == FieldType.monitor)
                .filter(field -> model.code.equals(overviewCode) || Arrays.asList(field.overview).contains(overviewCode))
                .map(field -> field.code)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private static boolean hasAction(Model model, String actionCode) {
        return model.actions.stream().anyMatch(action -> action.code.equals(actionCode));
    }

    private static String idFieldCode(Model model) {
        return model.fields.stream().filter(field -> field.id).map(field -> field.code).findFirst().orElse(null);
    }

    // 多条记录模型按页取到不满一页为止；单页上限与应用内置列表动作一致
    @SuppressWarnings("unchecked")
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
            record.put("name", model.fields.stream()
                    .filter(field -> field.list && !field.id && row.get(field.code) != null)
                    .map(field -> row.get(field.code))
                    .findFirst().orElse(id));
        }
        record.put("data", values);
        return record;
    }
}