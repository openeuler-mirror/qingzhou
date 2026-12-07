package qingzhou.registry.impl;

import java.util.Arrays;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.component.annotations.ReferenceCardinality;
import org.osgi.service.component.annotations.ReferencePolicy;
import qingzhou.dto.meta.App;
import qingzhou.dto.meta.Model;
import qingzhou.dto.meta.ModelAction;
import qingzhou.registry.PermissionChecker;
import qingzhou.registry.web.BuiltinAppHandler;

/**
 * 应用/模块/操作的角色判定：REST、AI 工具与监控端点共用同一 fail-closed 闸门。
 */
@Component
public class PermissionCheckerImpl implements PermissionChecker {
    // 与 Invoke 共用同一批处理器与同一匹配规则：能应答的请求才谈得上豁免模型级校验。
    // 处理器由各自组件注册，启动瞬间可能尚未就绪，此窗口内内置请求按无权限处理（短暂 403），不属错误
    @Reference(policy = ReferencePolicy.DYNAMIC, cardinality = ReferenceCardinality.MULTIPLE)
    private final Set<BuiltinAppHandler> builtinHandlers = ConcurrentHashMap.newKeySet();

    @Override
    public boolean isAllowed(App targetApp, String targetModel, String targetAction, String[] userRoles) {
        if (targetApp == null) return false; // 元数据缺失时不得放行

        // 检查应用级权限
        if (!matchesRoles(userRoles, targetApp.roles)) return false;

        for (Model model : targetApp.models) {
            if (!model.code.equals(targetModel)) continue;

            // 检查模块级权限：未声明则继承应用级
            if (!matchesRoles(userRoles, firstDeclared(model.roles, targetApp.roles))) return false;

            for (ModelAction action : model.actions) {
                if (!action.code.equals(targetAction)) continue;

                // 检查操作级权限：未声明则逐级继承（action → model → app）
                return matchesRoles(userRoles, firstDeclared(action.roles, model.roles, targetApp.roles));
            }
            return false;
        }

        // 系统内置请求不对应任何应用模块，走不到模型/动作级校验，因此这里在应用级角色通过后放行；
        // 是否属于内置请求只看是否有处理器注册，不要放宽为任意模型/动作
        return BuiltinAppHandler.find(builtinHandlers, targetModel, targetAction) != null;
    }

    // 返回第一个已声明的角色（fail-closed：全未声明则返回 null，由 matchesRoles 拒绝）。
    // 继承让角色只需在 App 级声明一次，model/action 默认跟随
    private String firstDeclared(String... declarations) {
        for (String declaration : declarations) {
            if (declaration != null && !declaration.trim().isEmpty()) return declaration;
        }
        return null;
    }

    private boolean matchesRoles(String[] actual, String declaration) {
        // 未声明即拒绝：放行会让「忘了声明角色」静默变成「所有人可操作」
        if (declaration == null || declaration.trim().isEmpty()) return false;

        Set<String> required = Arrays.stream(declaration.trim().split(","))
                .map(String::trim).filter(role -> !role.isEmpty()).collect(Collectors.toSet());
        if (required.isEmpty()) return false;

        // 显式声明 * 表示任意已认证用户（有主体即通过，不要求具体角色）
        if (required.contains("*")) return actual != null;

        if (actual == null) return false;

        return !Collections.disjoint(required, Arrays.asList(actual));
    }
}
