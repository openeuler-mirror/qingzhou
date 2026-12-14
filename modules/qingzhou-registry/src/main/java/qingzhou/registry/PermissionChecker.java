package qingzhou.registry;

import qingzhou.dto.meta.App;

public interface PermissionChecker {
    boolean isAllowed(App targetApp, String targetModel, String targetAction, String[] userRoles);

    /**
     * 角色匹配（fail-closed）：未声明即拒绝；显式 * 表示任意已认证用户。
     * 模型级鉴权与实例级通道（WebShell）共用，口径只此一处。
     */
    boolean matchesRoles(String[] actual, String declaration);
}
