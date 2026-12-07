package qingzhou.app.driver;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceRegistration;
import qingzhou.api.ActionFilter;
import qingzhou.api.AppContext;
import qingzhou.api.ModelBase;
import qingzhou.api.QingzhouApp;
import qingzhou.dto.RequestImpl;
import qingzhou.dto.meta.AppMeta;
import qingzhou.dto.meta.Model;
import qingzhou.registry.AppStubLocal;

public class AppContextImpl implements AppContext {
    // 应用元数据的对外通道是 AppStubLocal.getAppMeta()：此处收窄为包内可见，避免应用绕过接口直接读实现字段
    final AppMeta appMeta;

    private final AppDriver appDriver;
    private final BundleContext bundleContext;
    private File appTemp;

    Map<String, String> appConfig;
    String detectedPath;
    String detectedPidKey;
    boolean isPlaceholder;
    QingzhouApp qingzhouApp;
    final Map<Model, ModelBase> modelInstances = new HashMap<>();
    final Map<String, Method> actionMethods = new HashMap<>();

    private final File instanceFile = new File(System.getProperty("qingzhou.instance")); // 缓存，防止系统参数被应用覆盖

    // 应用启动过程中，可能被调用；运行期读多写少，用 COW 保证请求线程遍历安全
    final List<ActionFilter> actionFilters = new CopyOnWriteArrayList<>();

    private volatile ServiceRegistration<AppStubLocal> appRegistration;

    AppContextImpl(AppDriver appDriver, BundleContext bundleContext, AppMeta appMeta) {
        this.appDriver = appDriver;
        this.bundleContext = bundleContext;
        this.appMeta = appMeta;
    }

    void start() throws Exception {
        if (isPlaceholder) {
            // 占位实例不加载应用类：只暴露元数据，任何动作按"未探测到"拒绝
            appRegistration = bundleContext.registerService(AppStubLocal.class, new PlaceholderAppStub(), null);
            return;
        }

        qingzhouApp.start(this);
        modelInstances.values().forEach(ModelBase::start);

        // 注册本地应用
        AppStubLocal appStub = new AppStubLocalImpl(this);
        appRegistration = bundleContext.registerService(AppStubLocal.class, appStub, null);
    }

    void stop() {
        if (appRegistration != null) { // start 中途失败尚未注册时避免 NPE
            appRegistration.unregister();
        }

        if (isPlaceholder) return; // 占位实例未启动应用与模块，无需停止

        actionFilters.clear();
        modelInstances.values().forEach(ModelBase::stop);
        qingzhouApp.stop();
    }

    @Override
    public Map<String, String> getAppConfig() {
        return appConfig;
    }

    @Override
    public String getDetectedPath() {
        return detectedPath;
    }

    @Override
    public Long getDetectedPid() {
        // 按次读取而非缓存：目标进程重启后 PID 变化、实例不重装，只有重新读属性才能拿到新值
        String pid = bundleContext.getProperty(detectedPidKey);
        return pid == null ? null : Long.parseLong(pid);
    }

    @Override
    public File getRoot() {
        return instanceFile;
    }

    @Override
    public void addActionFilter(ActionFilter... actionFilter) {
        actionFilters.addAll(Arrays.asList(actionFilter));
    }

    @Override
    public File getTempDir() {
        // 惰性计算：code 可能由配置覆盖，须在覆盖生效后才确定，否则会落到 apps/null
        if (appTemp == null) {
            appTemp = Paths.get(getRoot().getAbsolutePath(), "temp", "apps", appMeta.getApp().code).toFile();
        }
        return appTemp;
    }

    @Override
    public <T> T getService(Class<T> type) {
        return getService(type, null);
    }

    @Override
    public <T> T getService(Class<T> type, String name) {
        return appDriver.getService(type, name);
    }

    // 占位实例不加载应用类：对外只暴露元数据，任何动作按"未探测到"拒绝
    private final class PlaceholderAppStub implements AppStubLocal {
        @Override
        public AppMeta getAppMeta() {
            return appMeta;
        }

        @Override
        public AppContext getAppContext() {
            return AppContextImpl.this;
        }

        @Override
        public void invokeApp(RequestImpl request) {
            request.getResponse().error("App not running, can not invoke Request.");
        }
    }
}
