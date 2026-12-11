package qingzhou.registry;

import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * 角色匹配 fail-closed 口径：模型级鉴权与 WebShell 通道共用，
 * 「未声明即拒绝」与「* 仅限已认证用户」两条边界不得回退。
 */
public class PermissionCheckerTest {
    @Test
    public void undeclaredDeclarationRejectsEveryone() {
        Assert.assertFalse(PermissionChecker.matchesRoles(new String[]{"admin"}, null));
        Assert.assertFalse(PermissionChecker.matchesRoles(new String[]{"admin"}, ""));
        Assert.assertFalse(PermissionChecker.matchesRoles(new String[]{"admin"}, " , "));
    }

    @Test
    public void wildcardRequiresAuthenticatedPrincipal() {
        Assert.assertFalse(PermissionChecker.matchesRoles(null, "*"));
        Assert.assertTrue(PermissionChecker.matchesRoles(new String[0], "*"));
        Assert.assertTrue(PermissionChecker.matchesRoles(new String[]{"viewer"}, "*"));
    }

    @Test
    public void roleIntersectionDecides() {
        Assert.assertTrue(PermissionChecker.matchesRoles(new String[]{"viewer", "admin"}, "admin,ops"));
        Assert.assertFalse(PermissionChecker.matchesRoles(new String[]{"viewer"}, "admin,ops"));
        Assert.assertFalse(PermissionChecker.matchesRoles(null, "admin"));
        Assert.assertTrue(PermissionChecker.matchesRoles(new String[]{"admin"}, " admin , ops "));
    }
}