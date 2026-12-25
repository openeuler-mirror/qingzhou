package qingzhou.registry.impl.builtin;

import qingzhou.dto.RequestImpl;
import qingzhou.registry.AppStub;
import qingzhou.registry.web.Invoke;

/**
 * 中心自答请求的处理器：由注册中心自己应答、不进应用侧分发的请求。两类语义由 {@link #modelBacked()} 显式区分：
 * <ul>
 * <li>系统约定请求（modelBacked=false）：model 段属系统约定（如 "-"）、不在应用元数据中，
 * 仅校验应用级角色、不写模型审计（如图标）；</li>
 * <li>平台实现的模型动作（modelBacked=true）：model 段是元数据中声明的真实模型，
 * 入口仍走完整的模型级 fail-closed 校验，审计按普通规则（如概览组合）。</li>
 * </ul>
 * 权限与审计口径均由 {@link Invoke} 按本声明推导，与分派共用同一匹配规则，避免多处判定漂移。
 *
 * <p>新增同类请求只需实现本接口并注册为 OSGi 服务，{@link Invoke} 与权限闸门本身都不必改动。
 * 各实现的 {@link #matches} 不得相互重叠。</p>
 */
public interface BuiltinAppHandler {
    /**
     * 是否命中本处理器（模型段 + 动作段）
     */
    boolean matches(String modelCode, String actionCode);

    /**
     * 请求是否指向元数据中声明的真实模型：决定权限与审计口径
     */
    boolean modelBacked();

    void handle(AppStub app, RequestImpl request);
}