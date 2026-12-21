package qingzhou.app.driver;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import qingzhou.api.*;
import qingzhou.dto.RequestImpl;
import qingzhou.dto.ResponseImpl;
import qingzhou.dto.meta.*;
import qingzhou.registry.AppStubLocal;
import qingzhou.registry.I18nService;

class AppStubLocalImpl implements AppStubLocal {
    private final AppContextImpl appContext;
    private final LocalMonitorTarget selection;
    private final List<ActionFilter> systemFilters;
    // 持有实时列表而非构造期快照：应用在启动之后新增的拦截器不应静默失效
    private final List<ActionFilter> appFilters;

    // 默认 action 由转换器按 DefaultAction 方法名生成，按名索引一次即可
    private static final Map<String, Method> DEFAULT_ACTION_METHODS = Arrays.stream(DefaultAction.class.getMethods())
            .filter(m -> m.getParameterCount() == 2 && m.getParameterTypes()[1] == Request.class)
            .collect(Collectors.toMap(Method::getName, m -> m));

    AppStubLocalImpl(AppContextImpl appContext) {
        this.appContext = appContext;
        this.selection = LocalMonitorTarget.of(appContext);

        I18nService i18nService = appContext.getService(I18nService.class);
        systemFilters = Collections.singletonList(new Validation(i18nService));
        appFilters = appContext.actionFilters; // 应用拦截器：排在系统拦截器之后、最终 action 之前
    }

    @Override
    public AppMeta getAppMeta() {
        return appContext.appMeta;
    }

    @Override
    public AppContext getAppContext() {
        return appContext;
    }

    @Override
    public String monitorTarget(Model model, boolean refresh) {
        return selection == null ? null : selection.current(refresh);
    }

    @Override
    public void invokeApp(RequestImpl request) throws Throwable {
        invokeApp(request, null);
    }

    @Override
    public void invokeApp(RequestImpl request, BooleanSupplier stillCurrent) throws Throwable {
        for (Model m : appContext.appMeta.getApp().models) {
            if (m.code.equals(request.getModel())) {
                for (ModelAction a : m.actions) {
                    if (a.code.equals(request.getAction())) {
                        request.setCurrentModel(m);
                        request.setCurrentModelAction(a);

                        FilterChain chain = new FilterChain() {
                            int index = 0;

                            @Override
                            public void doFilter() throws Throwable {
                                int next = index++;
                                if (next < systemFilters.size()) {
                                    systemFilters.get(next).doFilter(request, this);
                                } else if (next - systemFilters.size() < appFilters.size()) {
                                    appFilters.get(next - systemFilters.size()).doFilter(request, this);
                                } else if (stillCurrent == null || stillCurrent.getAsBoolean()) {
                                    invokeAction(request);
                                } else {
                                    request.getResponse().setSuccess(true);
                                }
                            }
                        };
                        chain.doFilter();
                        return;
                    }
                }
                // model 命中但 action 未声明：明确报错，与「无权限」(403) 区分，避免静默 404 且日志无痕迹
                request.getResponse().error("Action not found: " + request.getAction());
                return;
            }
        }
        // model 未声明：正常已被中心权限闸门 403 拦截，此处兜底覆盖 agent 侧直连等未经闸门的入口
        request.getResponse().error("Model not found: " + request.getModel());
    }

    private void invokeAction(RequestImpl request) throws Throwable {
        Model model = request.getCurrentModel();
        ModelAction action = request.getCurrentModelAction();

        ModelBase modelBase = appContext.modelInstances.get(model);
        if (action.isDefaultAction) { // 执行默认 action
            Method method = DEFAULT_ACTION_METHODS.get(action.methodName);
            invokeMethod(request, method, null, modelBase, request);
        } else { // 执行自定义 action
            Method method = appContext.actionMethods.get(AppDriver.resolveActionKey(model, action));
            if (method != null) {
                modelBase.setCurrentRequest(request);
                try {
                    invokeMethod(request, method, modelBase, request);
                } finally {
                    modelBase.clearCurrentRequest();
                }
            }
        }
    }

    private void invokeMethod(RequestImpl request, Method method, Object obj, Object... args) throws Throwable {
        ResponseImpl response = request.getResponse();
        response.setActionInvoked(true);
        try {
            method.invoke(obj, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
