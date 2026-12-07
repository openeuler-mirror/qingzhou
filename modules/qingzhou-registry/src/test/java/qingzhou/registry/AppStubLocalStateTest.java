package qingzhou.registry;

import java.lang.reflect.Proxy;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.api.AppContext;
import qingzhou.dto.meta.App;
import qingzhou.dto.meta.AppMeta;
import qingzhou.json.Json;
import qingzhou.json.impl.JsonImpl;

public class AppStubLocalStateTest {
    @Test
    public void detectState_appWithoutStateKeepsNull() {
        // 由旧版本驱动启动的应用没有状态
        Assert.assertNull(AppStubLocal.detectState(stub(new App(), 100L)));
    }

    @Test
    public void detectState_readsLatestPid() {
        App app = detectedApp("/opt/tomcat");

        Assert.assertEquals(AppStubLocal.detectState(stub(app, 100L)), App.STATE_RUNNING);
        // 进程退出后进程号被清空：状态随之变为未运行
        Assert.assertEquals(AppStubLocal.detectState(stub(app, null)), App.STATE_NOT_RUNNING);
    }

    @Test
    public void detectState_notFoundWhenNoInstallDir() {
        App app = detectedApp(null);

        Assert.assertEquals(AppStubLocal.detectState(stub(app, null)), App.STATE_NOT_FOUND);
    }

    @Test
    public void detectState_nonDetectedAppStaysRunning() {
        // 非探测型应用没有安装目录，刷新时也始终是运行中，不会被误判为未发现
        App app = new App();
        app.state = App.STATE_RUNNING;

        Assert.assertEquals(AppStubLocal.detectState(stub(app, null)), App.STATE_RUNNING);
    }

    @Test
    public void detectionEnabled_notSentOut() throws Exception {
        // 是否启用探测只在本进程内使用，不随注册报文和接口下发
        App app = new App();
        app.detectionEnabled = true;
        app.state = App.STATE_NOT_FOUND;
        AppMeta appMeta = new AppMeta();
        appMeta.setApp(app);
        JsonImpl json = new JsonImpl();
        json.init();

        String text = json.toJson(appMeta);

        Assert.assertFalse(text.contains("detectionEnabled"), text);
        Assert.assertTrue(text.contains("\"state\":\"notFound\""), text);
    }

    private static App detectedApp(String detectedPath) {
        App app = new App();
        app.detectionEnabled = true;
        app.detectedPath = detectedPath;
        app.state = App.STATE_RUNNING;
        return app;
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
