package qingzhou.registry;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Set;

import org.testng.Assert;
import org.testng.annotations.Test;

import qingzhou.dto.RequestImpl;
import qingzhou.dto.meta.App;
import qingzhou.dto.meta.Model;
import qingzhou.dto.meta.ModelAction;
import qingzhou.registry.impl.PermissionCheckerImpl;
import qingzhou.registry.web.BuiltinAppHandler;
import qingzhou.registry.web.IconAppHandler;

public class PermissionCheckerImplTest {
    private static final String[] ADMIN = {"admin"};
    private static final String[] VIEWER = {"viewer"};

    private static App app(String appRoles) {
        App app = new App();
        app.code = "app";
        app.roles = appRoles;

        Model model = new Model();
        model.code = "model";
        model.roles = null; // 未声明：验证继承
        ModelAction action = new ModelAction();
        action.code = "action";
        action.roles = null;
        model.actions.add(action);
        app.models.add(model);
        return app;
    }

    // 处理器集合由 OSGi 注入，测试按协作方注入而非构造参数
    @SuppressWarnings("unchecked")
    private static PermissionCheckerImpl checker(BuiltinAppHandler... handlers) throws Exception {
        PermissionCheckerImpl checker = new PermissionCheckerImpl();
        Field field = PermissionCheckerImpl.class.getDeclaredField("builtinHandlers");
        field.setAccessible(true);
        ((Set<BuiltinAppHandler>) field.get(checker)).addAll(Arrays.asList(handlers));
        return checker;
    }

    private boolean isAllowed(App targetApp, String targetModel, String targetAction, String[] userRoles) throws Exception {
        return checker().isAllowed(targetApp, targetModel, targetAction, userRoles);
    }

    @Test
    public void declaredRole_inheritedByModelAndAction() throws Exception {
        App app = app("admin");

        Assert.assertTrue(isAllowed(app, "model", "action", ADMIN)); // 继承应用级声明
        Assert.assertFalse(isAllowed(app, "model", "action", VIEWER));
        Assert.assertFalse(isAllowed(app, "model", "action", null)); // 未认证一律拒绝
    }

    @Test
    public void undeclaredRoles_failClosed() throws Exception {
        App app = app(null); // 应用级也未声明

        Assert.assertFalse(isAllowed(app, "model", "action", ADMIN));
        Assert.assertFalse(isAllowed(app, "model", "action", (String[]) null));
    }

    @Test
    public void actionDeclaredRole_narrowsFurther() throws Exception {
        App app = app("admin");
        Model model = app.models.iterator().next();
        model.actions.iterator().next().roles = "viewer";

        // 逐级 AND：每层声明都必须满足，子级声明只能收窄不能放宽
        Assert.assertTrue(isAllowed(app, "model", "action", new String[]{"admin", "viewer"}));
        Assert.assertFalse(isAllowed(app, "model", "action", ADMIN)); // 缺 viewer
        Assert.assertFalse(isAllowed(app, "model", "action", VIEWER)); // 缺 admin
    }

    @Test
    public void wildcard_allowsAnyAuthenticatedPrincipal() throws Exception {
        App app = app("*");

        Assert.assertTrue(isAllowed(app, "model", "action", VIEWER));
        Assert.assertTrue(isAllowed(app, "model", "action", new String[0])); // 已认证但无角色
        Assert.assertFalse(isAllowed(app, "model", "action", null));
    }

    @Test
    public void unknownModelOrAction_failClosed() throws Exception {
        App app = app("admin");

        Assert.assertFalse(isAllowed(app, "no-such-model", "action", ADMIN));
        Assert.assertFalse(isAllowed(app, "model", "no-such-action", ADMIN));
        Assert.assertFalse(isAllowed(null, "model", "action", ADMIN));
    }

    @Test
    public void builtinRequest_allowedOnlyWhenHandlerRegistered() throws Exception {
        App app = app("admin");
        String model = IconAppHandler.BUILTIN_MODEL_CODE;
        String icon = IconAppHandler.BUILTIN_ACTION_CODE_ICON;
        PermissionCheckerImpl withIcon = checker(new BuiltinAppHandler() {
            @Override
            public String modelCode() {
                return IconAppHandler.BUILTIN_MODEL_CODE;
            }

            @Override
            public String actionCode() {
                return IconAppHandler.BUILTIN_ACTION_CODE_ICON;
            }

            @Override
            public void handle(AppStub app, RequestImpl request) {
            }
        });

        Assert.assertFalse(checker().isAllowed(app, model, icon, ADMIN)); // 未注册处理器即拒绝
        Assert.assertTrue(withIcon.isAllowed(app, model, icon, ADMIN));
        Assert.assertFalse(withIcon.isAllowed(app, model, icon, VIEWER)); // 应用级角色未过
        Assert.assertFalse(withIcon.isAllowed(app, model, "action", ADMIN)); // 未注册的动作不放行
    }
}
