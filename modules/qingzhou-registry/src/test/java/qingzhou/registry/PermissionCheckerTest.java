package qingzhou.registry;

import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;
import qingzhou.registry.impl.PermissionCheckerImpl;

/**
 * 角色匹配 fail-closed 口径：模型级鉴权与 WebShell 通道共用，
 * 「未声明即拒绝」与「* 仅限已认证用户」两条边界不得回退。
 */
public class PermissionCheckerTest {
    private PermissionChecker permissionChecker;

    @BeforeClass
    public void init() {
        permissionChecker = new PermissionCheckerImpl();
    }

    @Test
    public void undeclaredDeclarationRejectsEveryone() {
        Assert.assertFalse(permissionChecker.matchesRoles(new String[]{"admin"}, null));
        Assert.assertFalse(permissionChecker.matchesRoles(new String[]{"admin"}, ""));
        Assert.assertFalse(permissionChecker.matchesRoles(new String[]{"admin"}, " , "));
    }

    @Test
    public void wildcardRequiresAuthenticatedPrincipal() {
        Assert.assertFalse(permissionChecker.matchesRoles(null, "*"));
        Assert.assertTrue(permissionChecker.matchesRoles(new String[0], "*"));
        Assert.assertTrue(permissionChecker.matchesRoles(new String[]{"viewer"}, "*"));
    }

    @Test
    public void roleIntersectionDecides() {
        Assert.assertTrue(permissionChecker.matchesRoles(new String[]{"viewer", "admin"}, "admin,ops"));
        Assert.assertFalse(permissionChecker.matchesRoles(new String[]{"viewer"}, "admin,ops"));
        Assert.assertFalse(permissionChecker.matchesRoles(null, "admin"));
        Assert.assertTrue(permissionChecker.matchesRoles(new String[]{"admin"}, " admin , ops "));
    }
}