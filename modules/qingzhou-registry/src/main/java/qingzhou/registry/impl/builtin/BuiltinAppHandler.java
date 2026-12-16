package qingzhou.registry.impl.builtin;

import qingzhou.dto.RequestImpl;
import qingzhou.registry.AppStub;
import qingzhou.registry.web.Invoke;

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
}
