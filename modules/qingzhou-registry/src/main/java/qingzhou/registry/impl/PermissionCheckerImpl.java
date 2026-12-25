package qingzhou.registry.impl;

import java.util.Arrays;
import java.util.Collections;
import java.util.Set;
import java.util.stream.Collectors;

import org.osgi.service.component.annotations.Component;
import qingzhou.dto.meta.App;
import qingzhou.dto.meta.Model;
import qingzhou.dto.meta.ModelAction;
import qingzhou.registry.PermissionChecker;

/**
 * 应用/模型/动作的角色判定：REST、AI 工具与监控端点共用同一 fail-closed 闸门。
 */
@Component
public class PermissionCheckerImpl implements PermissionChecker {
    @Override
    public boolean isAllowed(App targetApp, String targetModel, String targetAction, String[] userRoles) {
        if (targetApp == null) return false; // 元数据缺失时不得放行

        // 检查应用级权限
        if (!matchesRoles(userRoles, targetApp.roles)) return false;

        for (Model model : targetApp.models) {
            if (!model.code.equals(targetModel)) continue;

            // 检查模型级权限：未声明则继承应用级
            if (!matchesRoles(userRoles, firstDeclared(model.roles, targetApp.roles))) return false;

            for (ModelAction action : model.actions) {
                if (!action.code.equals(targetAction)) continue;

                // 检查动作级权限：未声明则逐级继承（action → model → app）
                return matchesRoles(userRoles, firstDeclared(action.roles, model.roles, targetApp.roles));
            }
            return false;
        }

        // 未声明的 model 一律拒绝（fail-closed）：放行会让携带伪造 model 段的请求绕过模型/动作级角色限制。
        // 系统约定请求（BuiltinAppHandler 且 modelBacked=false）的 model 段不在元数据中，其应用级豁免
        // 由调用方（Invoke）按已注册处理器的显式声明判定；指向真实模型的中心自答请求仍走本闸门，闸门本身不留口子。
        return false;
    }

    @Override
    public boolean matchesRoles(String[] actual, String declaration) {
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

    // 返回第一个已声明的角色（fail-closed：全未声明则返回 null，由 matchesRoles 拒绝）。
    // 继承让角色只需在 App 级声明一次，model/action 默认跟随
    private String firstDeclared(String... declarations) {
        for (String declaration : declarations) {
            if (declaration != null && !declaration.trim().isEmpty()) return declaration;
        }
        return null;
    }
}
