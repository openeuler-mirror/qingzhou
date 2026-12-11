package qingzhou.registry;

import java.util.Arrays;
import java.util.Collections;
import java.util.Set;
import java.util.stream.Collectors;

import qingzhou.dto.meta.App;

public interface PermissionChecker {
    boolean isAllowed(App targetApp, String targetModel, String targetAction, String[] userRoles);

    /**
     * 角色匹配（fail-closed）：未声明即拒绝；显式 * 表示任意已认证用户。
     * 模型级鉴权与实例级通道（WebShell）共用，口径只此一处。
     */
    static boolean matchesRoles(String[] actual, String declaration) {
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
