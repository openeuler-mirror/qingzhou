package qingzhou.registry;

import java.lang.reflect.Proxy;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.api.AppContext;
import qingzhou.dto.meta.App;
import qingzhou.dto.meta.AppMeta;

public class AppStubLocalStateTest {
    @Test
    public void detectState_builtinAppHasNoState() {
        Assert.assertNull(AppStubLocal.detectState(stub(new App(), 100L)));
    }

    @Test
    public void detectState_readsLatestPid() {
        App app = new App();
        app.detectedPath = "/opt/tomcat";
        app.state = App.STATE_RUNNING;

        Assert.assertEquals(AppStubLocal.detectState(stub(app, 100L)), App.STATE_RUNNING);
        // 进程退出后进程号被清空：状态随之变为未运行
        Assert.assertEquals(AppStubLocal.detectState(stub(app, null)), App.STATE_NOT_RUNNING);
    }

    @Test
    public void detectState_notFoundWhenNoInstallDir() {
        App app = new App();
        app.state = App.STATE_NOT_FOUND;

        Assert.assertEquals(AppStubLocal.detectState(stub(app, null)), App.STATE_NOT_FOUND);
    }

    private static AppStubLocal stub(App app, Long pid) {
        AppMeta appMeta = new AppMeta();
        appMeta.setApp(app);
        AppContext appContext = (AppContext) Proxy.newProxyInstance(
                AppStubLocalStateTest.class.getClassLoader(),
                new Class<?>[]{AppContext.class},
                (proxy, method, args) -> {
                    if ("getDetectedPid".equals(method.getName())) return pid;
                    Class<?> returnType = method.getReturnType();
                    if (returnType == boolean.class) return false;
                    return null;
                });
        return new AppStubLocal() {
            @Override
            public AppMeta getAppMeta() {
                return appMeta;
            }

            @Override
            public AppContext getAppContext() {
                return appContext;
            }

            @Override
            public void invokeApp(qingzhou.dto.RequestImpl request) {
                throw new UnsupportedOperationException();
            }
        };
    }
}
