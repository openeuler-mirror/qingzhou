package qingzhou.registry.web;

import java.util.Collection;

import qingzhou.dto.RequestImpl;
import qingzhou.registry.AppStub;

/**
 * 系统内置请求的处理器：这类请求不对应任何应用模型/动作，由 {@link Invoke} 在权限校验后按模型码与动作码直接分派，
 * 不进应用侧分发、不写模型审计。
 *
 * <p>新增同类请求只需实现本接口并注册为 OSGi 服务，{@link Invoke} 与权限判定都不必改动。</p>
 */
public interface BuiltinAppHandler {
    String modelCode();

    String actionCode();

    void handle(AppStub app, RequestImpl request);

    // 匹配规则只此一处：分派与权限豁免都以此为准，避免两边判定漂移
    static BuiltinAppHandler find(Collection<BuiltinAppHandler> handlers, String modelCode, String actionCode) {
        for (BuiltinAppHandler handler : handlers) {
            if (handler.modelCode().equals(modelCode) && handler.actionCode().equals(actionCode)) return handler;
        }
        return null;
    }
}
