package qingzhou.registry;

import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;
import qingzhou.dto.meta.App;
import qingzhou.dto.meta.Model;
import qingzhou.dto.meta.ModelAction;
import qingzhou.registry.impl.PermissionCheckerImpl;

/**
 * 角色匹配 fail-closed 口径：模型级鉴权与 WebShell 通道共用，
 * 「未声明即拒绝」与「* 仅限已认证用户」两条边界不得回退。
 * 模型/动作未声明同样拒绝：伪造 model 段不得绕过模型级角色限制。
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

    // —— isAllowed：应用/模型/动作三级判定 ——

    @Test
    public void undeclaredModelRejectsEvenWithAppRole() {
        App app = app("admin", model("m", null, action("show", null)));
        // 伪造/拼错的 model 段不得借应用级角色放行
        Assert.assertFalse(permissionChecker.isAllowed(app, "not-exists", "show", new String[]{"admin"}));
    }

    @Test
    public void undeclaredActionRejects() {
        App app = app("admin", model("m", null, action("show", null)));
        Assert.assertFalse(permissionChecker.isAllowed(app, "m", "not-exists", new String[]{"admin"}));
    }

    @Test
    public void nullAppRejects() {
        Assert.assertFalse(permissionChecker.isAllowed(null, "m", "show", new String[]{"admin"}));
    }

    @Test
    public void rolesInheritDownLevels() {
        App app = app("admin", model("m", null, action("show", null)));
        Assert.assertTrue(permissionChecker.isAllowed(app, "m", "show", new String[]{"admin"}));
        Assert.assertFalse(permissionChecker.isAllowed(app, "m", "show", new String[]{"viewer"}));
    }

    @Test
    public void declaredLevelOverridesInheritance() {
        // 模型级声明收紧：应用级 admin 不再放行
        App app = app("admin,ops", model("m", "ops", action("show", null)));
        Assert.assertFalse(permissionChecker.isAllowed(app, "m", "show", new String[]{"admin"}));
        Assert.assertTrue(permissionChecker.isAllowed(app, "m", "show", new String[]{"ops"}));

        // 动作级声明收紧：模型级未声明、继承应用级 admin,ops，动作级仅 admin 放行
        App app2 = app("admin,ops", model("m", null, action("show", "admin")));
        Assert.assertFalse(permissionChecker.isAllowed(app2, "m", "show", new String[]{"ops"}));
        Assert.assertTrue(permissionChecker.isAllowed(app2, "m", "show", new String[]{"admin"}));
    }

    @Test
    public void undeclaredAppRoleRejectsEveryone() {
        App app = app(null, model("m", null, action("show", null)));
        Assert.assertFalse(permissionChecker.isAllowed(app, "m", "show", new String[]{"admin"}));
    }

    private static App app(String roles, Model... models) {
        App app = new App();
        app.code = "test-app";
        app.roles = roles == null ? "" : roles;
        for (Model model : models) app.models.add(model);
        return app;
    }

    private static Model model(String code, String roles, ModelAction... actions) {
        Model model = new Model();
        model.code = code;
        model.roles = roles == null ? "" : roles;
        for (ModelAction action : actions) model.actions.add(action);
        return model;
    }

    private static ModelAction action(String code, String roles) {
        ModelAction action = new ModelAction();
        action.code = code;
        action.roles = roles == null ? "" : roles;
        return action;
    }
}