package qingzhou.registry.impl;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import org.osgi.service.cm.Configuration;
import org.osgi.service.cm.ConfigurationAdmin;
import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.api.AppContext;
import qingzhou.api.FieldType;
import qingzhou.dto.RequestImpl;
import qingzhou.dto.meta.*;
import qingzhou.logger.Logger;
import qingzhou.monitor.api.Metric;
import qingzhou.registry.*;
import qingzhou.registry.monitor.AppMonitorMetrics;

public class RegistryImplTest {
    private static final String APP_CODE_1 = "app-one";
    private static final String APP_CODE_2 = "app-two";
    private static final String REMOTE_INSTANCE_ID = "remote-instance-1";

    // ===================== 本地应用注册与注销 =====================

    @Test
    public void bindApp_localApp_getLocalAppReturnsStub() {
        RegistryImpl registry = newRegistry();
        AppStubLocal stub = newLocalApp(APP_CODE_1);

        registry.bindApp(stub);

        Assert.assertEquals(registry.getLocalApp(APP_CODE_1), stub);
        Assert.assertTrue(registry.getAllLocalApps().contains(APP_CODE_1));
        Assert.assertEquals(registry.getAllLocalApps().size(), 1);
    }

    @Test
    public void unbindApp_localApp_getLocalAppReturnsNull() {
        RegistryImpl registry = newRegistry();
        AppStubLocal stub = newLocalApp(APP_CODE_1);
        registry.bindApp(stub);

        registry.unbindApp(stub);

        Assert.assertNull(registry.getLocalApp(APP_CODE_1));
        Assert.assertFalse(registry.getAllLocalApps().contains(APP_CODE_1));
        Assert.assertTrue(registry.getAllLocalApps().isEmpty());
    }

    @Test
    public void bindAppDuplicateCode_localApp_lastRegistrationWins() {
        RegistryImpl registry = newRegistry();
        AppStubLocal first = newLocalApp(APP_CODE_1);
        AppStubLocal second = newLocalApp(APP_CODE_1);
        registry.bindApp(first);

        registry.bindApp(second);

        Assert.assertEquals(registry.getLocalApp(APP_CODE_1), second);
        Assert.assertNotSame(registry.getLocalApp(APP_CODE_1), first);
        Assert.assertEquals(registry.getAllLocalApps().size(), 1);
    }

    @Test(timeOut = 45_000)
    public void rebindApp_monitorFailuresFollowCurrentInstance() throws InterruptedException {
        RegistryImpl registry = newRegistry();
        AppStubLocal old = failingMonitor(APP_CODE_1, "stats");
        AppStubLocal removed = failingMonitor("removed", "stats");
        AtomicBoolean isRecovered = new AtomicBoolean();
        registry.bindApp(old);
        registry.bindApp(monitoredApp(APP_CODE_2, request -> request.getResponse().setSuccess(
                "recovery".equals(request.getModel()) && isRecovered.get()), "stats", "recovery"));
        registry.bindApp(removed);

        AppMonitorMetrics monitor = newAppMonitor(registry, newLoggerStub());
        monitor.activate();
        try {
            Map<String, Double> first = targetFailures(awaitSnapshot(monitor, "monitor_errors_total", 4));
            Assert.assertEquals(first.size(), 4);
            Assert.assertEquals(first.get(APP_CODE_2 + "/recovery"), Double.valueOf(1));
            isRecovered.set(true);
            registry.bindApp(failingMonitor(APP_CODE_1, "stats"));
            registry.unbindApp(old);
            registry.unbindApp(removed);

            Map<String, Double> failures = targetFailures(awaitSnapshot(monitor, "monitor_errors_total", 6));
            Assert.assertEquals(failures.get(APP_CODE_1 + "/stats"), Double.valueOf(1));
            Assert.assertEquals(failures.get(APP_CODE_2 + "/stats"), Double.valueOf(2));
            Assert.assertFalse(failures.containsKey(APP_CODE_2 + "/recovery"));
            Assert.assertFalse(failures.containsKey("removed/stats"));
            Assert.assertEquals(failures.size(), 2);
        } finally {
            monitor.deactivate();
        }
    }

    @Test(timeOut = 75_000)
    public void rebindApp_lateResultsDoNotChangeNewInstanceFailures() throws InterruptedException {
        RegistryImpl registry = newRegistry();
        CompletableFuture<Void> releaseOld = new CompletableFuture<>();
        CountDownLatch oldResults = new CountDownLatch(2);
        String delayedError = "late failure from the old instance";
        String[] models = {"lateSuccess", "lateFailure"};
        AppStubLocal old = monitoredApp(APP_CODE_1, request -> {
            releaseOld.join();
            if ("lateFailure".equals(request.getModel())) throw new IllegalStateException(delayedError);
            request.getResponse().setSuccess(true);
            request.getResponse().setData(Collections.singletonMap("value", 99));
        }, models);
        registry.bindApp(old);
        // 等待旧调用确实记录异常并生成样本，避免只放开阻塞就检查新实例。
        AppMonitorMetrics monitor = newAppMonitor(registry, newLoggerStub(warning -> {
            if (warning.contains(delayedError)) oldResults.countDown();
        }));
        setField(monitor, "i18nService", (I18nService) (text, lang, args) -> {
            oldResults.countDown();
            return "value";
        });
        monitor.activate();
        try {
            awaitSnapshot(monitor, "monitor_collect_timeouts_total", 2);
            registry.bindApp(failingMonitor(APP_CODE_1, models));
            registry.unbindApp(old);

            // 等新实例的首轮失败已经发布，再让旧调用分别成功和失败。
            assertBothFailed(awaitSnapshot(monitor, "monitor_errors_total", 2), 1);
            releaseOld.complete(null);
            Assert.assertTrue(oldResults.await(10, TimeUnit.SECONDS), "旧实例的成功或失败未处理完成");
            Set<Metric> snapshot = awaitSnapshot(monitor, "monitor_errors_total", 4);
            Assert.assertTrue(snapshot.stream().anyMatch(metric -> "monitor_errors_total".equals(metric.getName())
                    && "invoke".equals(metric.getLabels().get("stage")) && metric.getValue() == 1));
            assertBothFailed(snapshot, 2);
        } finally {
            releaseOld.complete(null);
            monitor.deactivate();
        }
    }

    @Test(timeOut = 75_000)
    public void monitor_lateResultsDoNotOverwriteNextRound() throws InterruptedException {
        RegistryImpl registry = newRegistry();
        CompletableFuture<Void> release = new CompletableFuture<>();
        CountDownLatch lateValue = new CountDownLatch(1);
        Map<String, Integer> calls = new ConcurrentHashMap<>();
        registry.bindApp(monitoredApp(APP_CODE_1, request -> {
            String model = request.getModel();
            int round = calls.merge(model, 1, Integer::sum);
            if ("healthy".equals(model)) {
                request.getResponse().setSuccess(true);
                request.getResponse().setData(Collections.singletonMap("value", round));
                return;
            }
            if (round == 1 && model.startsWith("late")) {
                release.join();
                if ("lateException".equals(model)) throw new IllegalStateException("late error");
                if ("lateSuccess".equals(model)) {
                    request.getResponse().setSuccess(true);
                    request.getResponse().setData(Collections.singletonMap("value", 99));
                    return;
                }
            }
            // recovery 第二轮成功但无数值，也应清除首轮的连续失败次数。
            request.getResponse().setSuccess(round == 2
                    && !"steady".equals(model) && !"lateSuccess".equals(model));
        }, "steady", "lateSuccess", "lateException", "lateResponse", "recovery", "healthy"));
        AppMonitorMetrics monitor = newAppMonitor(registry, newLoggerStub());
        setField(monitor, "i18nService", (I18nService) (text, lang, args) -> {
            if (release.isDone()) lateValue.countDown();
            return "value";
        });
        monitor.activate();
        try {
            Map<String, Double> first = targetFailures(awaitSnapshot(monitor, "monitor_errors_total", 2));
            Assert.assertEquals(first.size(), 5, first.toString());
            Assert.assertEquals(first.get(APP_CODE_1 + "/steady"), Double.valueOf(1));
            Assert.assertEquals(first.get(APP_CODE_1 + "/recovery"), Double.valueOf(1));

            // 被跳过的三个目标仍计入目标总数，不记为成功或再次失败。
            Set<Metric> second = awaitSnapshot(monitor, "monitor_errors_total", 3);
            assertHealthySample(second, 2);
            Map<String, Double> skipped = targetFailures(second);
            Assert.assertEquals(skipped.size(), 4, skipped.toString());
            Assert.assertEquals(skipped.get(APP_CODE_1 + "/steady"), Double.valueOf(2));
            for (String model : Arrays.asList("lateSuccess", "lateException", "lateResponse")) {
                Assert.assertEquals(calls.get(model), Integer.valueOf(1));
                Assert.assertEquals(skipped.get(APP_CODE_1 + "/" + model), Double.valueOf(1));
            }
            release.complete(null);
            Assert.assertTrue(lateValue.await(10, TimeUnit.SECONDS), "旧调用尚未生成样本");

            // 第三轮有三个失败响应，加上第一轮迟到的真实失败响应，跳过不影响计数。
            Set<Metric> third = awaitSnapshot(monitor, "monitor_errors_total", 7);
            assertHealthySample(third, 3);
            Map<String, Double> failures = targetFailures(third);
            Assert.assertEquals(failures.size(), 3, failures.toString());
            Assert.assertEquals(failures.get(APP_CODE_1 + "/steady"), Double.valueOf(3));
            Assert.assertEquals(failures.get(APP_CODE_1 + "/lateSuccess"), Double.valueOf(2));
            Assert.assertEquals(failures.get(APP_CODE_1 + "/recovery"), Double.valueOf(1));
            Map<String, Double> errors = metricValuesByLabel(third, "monitor_errors_total", "stage");
            Assert.assertEquals(errors.size(), 2, errors.toString());
            Assert.assertEquals(errors.get("invoke"), Double.valueOf(1));
            Assert.assertEquals(errors.get("response"), Double.valueOf(7));
        } finally {
            release.complete(null);
            monitor.deactivate();
        }
    }

    @Test(timeOut = 30_000)
    public void monitor_switchDuringCollection_refreshesCompletedModelsWithinRound() throws InterruptedException {
        RegistryImpl registry = newRegistry();
        CompletableFuture<Void> release = new CompletableFuture<>();
        CompletableFuture<Void> firstSample = new CompletableFuture<>();
        AtomicBoolean switched = new AtomicBoolean();
        Map<String, Integer> calls = new ConcurrentHashMap<>();
        registry.bindApp(monitoredApp(APP_CODE_1, request -> release.join(), "blocked"));
        registry.bindApp(withMonitorModels(new StubLocalApp(APP_CODE_2) {
            @Override
            public String monitorTarget(Model model, boolean refresh) {
                return switched.get() ? "B" : "A";
            }

            @Override
            public void invokeApp(RequestImpl request) {
                String model = request.getModel();
                calls.merge(model, 1, Integer::sum);
                int value = switched.get() ? 37 : 11;
                if ("dashboard".equals(model)) {
                    firstSample.join();
                    switched.set(true);
                }
                request.getResponse().setSuccess(true);
                request.getResponse().setData(Collections.singletonMap("value", value));
            }
        }, "host", "dashboard"));
        AppMonitorMetrics monitor = newAppMonitor(registry, newLoggerStub());
        setField(monitor, "i18nService", (I18nService) (text, lang, args) -> {
            firstSample.complete(null);
            return "value";
        });
        monitor.activate();
        try {
            Set<Metric> snapshot = awaitSnapshot(monitor, "monitor_collect_timeouts_total", 1);
            Map<String, Double> values = metricValuesByLabel(snapshot, "monitor_value", "model");
            for (String model : Arrays.asList("host", "dashboard")) {
                Assert.assertEquals(values.get(model), Double.valueOf(37), model);
                Assert.assertEquals(calls.get(model), Integer.valueOf(2), model);
            }
            Assert.assertEquals(targetFailures(snapshot), Collections.singletonMap(APP_CODE_1 + "/blocked", 1.0));
        } finally {
            firstSample.complete(null);
            release.complete(null);
            monitor.deactivate();
        }
    }

    private static void assertHealthySample(Set<Metric> metrics, int round) {
        Assert.assertEquals(metricValuesByLabel(metrics, "monitor_value", "model"),
                Collections.singletonMap("healthy", (double) round));
        Assert.assertTrue(metrics.stream().anyMatch(m -> "monitor_targets".equals(m.getName()) && m.getValue() == 6));
        Assert.assertTrue(metrics.stream().anyMatch(m -> "monitor_collect_timeouts_total".equals(m.getName())
                && m.getValue() == 3));
    }

    private static AppMonitorMetrics newAppMonitor(Registry registry, Logger logger) {
        AppMonitorMetrics monitor = new AppMonitorMetrics();
        setField(monitor, "registry", registry);
        setField(monitor, "logger", logger);
        return monitor;
    }

    private static AppStubLocal failingMonitor(String appCode, String... models) {
        return monitoredApp(appCode, request -> request.getResponse().setSuccess(false), models);
    }

    private static AppStubLocal monitoredApp(String appCode, Consumer<RequestImpl> monitor, String... models) {
        return withMonitorModels(new StubLocalApp(appCode) {
            @Override
            public void invokeApp(RequestImpl request) {
                monitor.accept(request);
            }
        }, models);
    }

    private static AppStubLocal withMonitorModels(StubLocalApp stub, String... models) {
        for (String code : models) {
            Model model = new Model();
            model.code = code;
            ModelAction action = new ModelAction();
            action.code = Constants.ACTION_CODE_MONITOR;
            model.actions.add(action);
            ModelField field = new ModelField();
            field.code = "value";
            field.field_type = FieldType.monitor;
            model.fields.add(field);
            stub.getAppMeta().getApp().models.add(model);
        }
        return stub;
    }

    private static void assertBothFailed(Set<Metric> snapshot, double expected) {
        Map<String, Double> failures = targetFailures(snapshot);
        Assert.assertEquals(failures.get(APP_CODE_1 + "/lateSuccess"), Double.valueOf(expected), failures.toString());
        Assert.assertEquals(failures.get(APP_CODE_1 + "/lateFailure"), Double.valueOf(expected), failures.toString());
        Assert.assertEquals(failures.size(), 2);
        Assert.assertFalse(snapshot.stream().anyMatch(metric -> "monitor_value".equals(metric.getName())));
    }

    private static Map<String, Double> targetFailures(Set<Metric> snapshot) {
        return metricValuesByLabel(snapshot, "monitor_target_failures", "target");
    }

    private static Map<String, Double> metricValuesByLabel(Set<Metric> snapshot, String name, String label) {
        Map<String, Double> values = new HashMap<>();
        for (Metric metric : snapshot) {
            if (!name.equals(metric.getName())) continue;
            String key = metric.getLabels().get(label);
            Assert.assertNull(values.put(key, metric.getValue()), "重复指标 " + name + ": " + key);
        }
        return values;
    }

    // 等待指定的错误或超时计数，等待上限由各用例的 timeOut 控制。
    private static Set<Metric> awaitSnapshot(AppMonitorMetrics monitor, String name, int expected)
            throws InterruptedException {
        while (true) {
            Set<Metric> snapshot = monitor.collectMetrics();
            for (Metric metric : snapshot) {
                if (!name.equals(metric.getName())) continue;
                if ("monitor_errors_total".equals(name) && !"response".equals(metric.getLabels().get("stage"))) continue;
                if (metric.getValue() < expected) continue;
                Assert.assertEquals(metric.getValue(), (double) expected, name);
                return snapshot;
            }
            Thread.sleep(50);
        }
    }

    @Test
    public void bindAndUnbindApp_registryDataVersion_changed() throws InterruptedException {
        RegistryImpl registry = newRegistry();
        AppStubLocal stub = newLocalApp(APP_CODE_1);
        long beforeBind = registry.getRegistryDataVersion();

        Thread.sleep(10);
        registry.bindApp(stub);
        long afterBind = registry.getRegistryDataVersion();

        Thread.sleep(10);
        registry.unbindApp(stub);
        long afterUnbind = registry.getRegistryDataVersion();

        Assert.assertTrue(afterBind > beforeBind);
        Assert.assertTrue(afterUnbind > afterBind);
    }

    @Test
    public void unregisteredCode_getLocalApp_returnNull() {
        RegistryImpl registry = newRegistry();

        Assert.assertNull(registry.getLocalApp(APP_CODE_1));
    }

    // ===================== 远程实例注册与注销 =====================

    @Test
    public void addRemoteApps_instance_getRemoteInstanceReturns() {
        RegistryImpl registry = newRegistry();
        InstanceInfo remote = newRemoteInstance(REMOTE_INSTANCE_ID, APP_CODE_1);

        registry.addRemoteInstance(remote);

        Assert.assertEquals(registry.getRemoteInstance(REMOTE_INSTANCE_ID), remote);
        Assert.assertTrue(registry.getAllRemoteInstances().contains(REMOTE_INSTANCE_ID));
    }

    @Test
    public void addRemoteInstanceInfoNewInstanceId_registryDataVersion_changed() throws InterruptedException {
        RegistryImpl registry = newRegistry();
        InstanceInfo remote = newRemoteInstance(REMOTE_INSTANCE_ID, APP_CODE_1);
        long before = registry.getRegistryDataVersion();

        Thread.sleep(10);
        registry.addRemoteInstance(remote);

        Assert.assertTrue(registry.getRegistryDataVersion() > before);
        Assert.assertTrue(remote.getRefreshTime() > 0);
    }

    @Test
    public void addRemoteInstanceInfoExistingInstanceId_registryDataVersion_changed() throws InterruptedException {
        RegistryImpl registry = newRegistry();
        InstanceInfo first = newRemoteInstance(REMOTE_INSTANCE_ID, APP_CODE_1);
        Thread.sleep(10);
        registry.addRemoteInstance(first);
        long versionAfterFirst = registry.getRegistryDataVersion();

        Thread.sleep(10);
        InstanceInfo second = newRemoteInstance(REMOTE_INSTANCE_ID, APP_CODE_2);
        registry.addRemoteInstance(second);

        // 重注册携带新的共享密钥，数据确实变更：版本必须递增，否则前端轮询感知不到
        Assert.assertTrue(registry.getRegistryDataVersion() > versionAfterFirst);
        Assert.assertEquals(registry.getRemoteInstance(REMOTE_INSTANCE_ID), second);
        // 重复注册也必须刷新存活时间：否则新对象 lastRefreshTime=0，会被健康检查立即剔除（实例周期性抖动的根因）
        Assert.assertTrue(second.getRefreshTime() > 0);
        Assert.assertTrue(first.getRefreshTime() > 0);
    }

    @Test
    public void removeRemoteApps_instance_getRemoteInstanceReturnsNull() throws InterruptedException {
        RegistryImpl registry = newRegistry();
        InstanceInfo remote = newRemoteInstance(REMOTE_INSTANCE_ID, APP_CODE_1);
        Thread.sleep(10);
        registry.addRemoteInstance(remote);
        long before = registry.getRegistryDataVersion();

        Thread.sleep(10);
        registry.removeRemoteInstance(REMOTE_INSTANCE_ID);

        Assert.assertNull(registry.getRemoteInstance(REMOTE_INSTANCE_ID));
        Assert.assertFalse(registry.getAllRemoteInstances().contains(REMOTE_INSTANCE_ID));
        Assert.assertTrue(registry.getRegistryDataVersion() > before);
    }

    @Test
    public void removeRemoteInstance_recordedAsOffline_untilSameHostAndPortRegistersAgain() {
        RegistryImpl registry = newRegistry();
        registry.addRemoteInstance(newRemoteInstance(REMOTE_INSTANCE_ID, APP_CODE_1));

        registry.removeRemoteInstance(REMOTE_INSTANCE_ID);

        // 被移除的实例留一条离线记录：保留注册时的基本字段、应用清单与最后一次续期时间
        Assert.assertEquals(registry.getOfflineInstances().size(), 1);
        InstanceInfo offline = registry.getOfflineInstances().get(0);
        Assert.assertEquals(offline.getHost(), "remote-host");
        Assert.assertEquals(offline.getPlatformVersion(), "version1.0");
        Assert.assertTrue(offline.getRefreshTime() > 0);
        Assert.assertEquals(offline.getAppMetas().size(), 1);
        Assert.assertEquals(offline.getAppMetas().get(0).getApp().code, APP_CODE_1);

        // 同一主机和端口的实例重新上线后，离线记录清除
        registry.addRemoteInstance(newRemoteInstance("another-instance", APP_CODE_1));
        Assert.assertTrue(registry.getOfflineInstances().isEmpty());

        // 移除不存在的实例不会产生离线记录
        registry.removeRemoteInstance("not-exists");
        Assert.assertTrue(registry.getOfflineInstances().isEmpty());
    }

    @Test
    public void unregisteredInstanceId_getRemoteInstance_returnNull() {
        RegistryImpl registry = newRegistry();

        Assert.assertNull(registry.getRemoteInstance(REMOTE_INSTANCE_ID));
    }

    @Test
    public void clearOfflineInstances_offlineRecords_removedOnlineKept() {
        RegistryImpl registry = newRegistry();
        registry.addRemoteInstance(newRemoteInstance(REMOTE_INSTANCE_ID, "host-1", 7900, APP_CODE_1));
        registry.addRemoteInstance(newRemoteInstance("remote-instance-2", "host-2", 7900, APP_CODE_2));
        registry.addRemoteInstance(newRemoteInstance("online-instance", "host-3", 7900, APP_CODE_1));
        registry.removeRemoteInstance(REMOTE_INSTANCE_ID);
        registry.removeRemoteInstance("remote-instance-2");
        Assert.assertEquals(registry.getOfflineInstances().size(), 2);

        Assert.assertEquals(registry.clearOfflineInstances(), 2);

        // 只清离线记录：在线实例与其应用不受影响
        Assert.assertTrue(registry.getOfflineInstances().isEmpty());
        Assert.assertNotNull(registry.getRemoteInstance("online-instance"));
        Assert.assertEquals(registry.getAllRemoteApps("online-instance").size(), 1);
        // 幂等：没有离线记录时再清一次返回 0
        Assert.assertEquals(registry.clearOfflineInstances(), 0);
    }

    // ===================== 远程应用列表与远程 AppStub =====================

    @Test
    public void getAllRemoteApps_registeredInstance_returnAppCodes() {
        RegistryImpl registry = newRegistry();
        registry.addRemoteInstance(newRemoteInstance(REMOTE_INSTANCE_ID, APP_CODE_1, APP_CODE_2));

        List<String> appCodes = registry.getAllRemoteApps(REMOTE_INSTANCE_ID);

        Assert.assertNotNull(appCodes);
        Assert.assertEquals(appCodes.size(), 2);
        Assert.assertTrue(appCodes.contains(APP_CODE_1));
        Assert.assertTrue(appCodes.contains(APP_CODE_2));
    }

    @Test
    public void getAllRemoteApps_unregisteredInstanceId_returnNull() {
        RegistryImpl registry = newRegistry();

        Assert.assertNull(registry.getAllRemoteApps(REMOTE_INSTANCE_ID));
    }

    @Test
    public void getRemoteApp_registeredInstanceAndCode_returnStub() {
        RegistryImpl registry = newRegistry();
        registry.addRemoteInstance(newRemoteInstance(REMOTE_INSTANCE_ID, APP_CODE_1));

        AppStubRemote remoteApp = registry.getRemoteApp(REMOTE_INSTANCE_ID, APP_CODE_1);

        Assert.assertNotNull(remoteApp);
        Assert.assertNotNull(remoteApp.getAppMeta());
        Assert.assertEquals(remoteApp.getAppMeta().getApp().code, APP_CODE_1);
    }

    @Test
    public void getRemoteApp_unknownCode_returnNull() {
        RegistryImpl registry = newRegistry();
        registry.addRemoteInstance(newRemoteInstance(REMOTE_INSTANCE_ID, APP_CODE_1));

        Assert.assertNull(registry.getRemoteApp(REMOTE_INSTANCE_ID, APP_CODE_2));
    }

    @Test
    public void getRemoteApp_unknownInstanceId_returnNull() {
        RegistryImpl registry = newRegistry();

        Assert.assertNull(registry.getRemoteApp(REMOTE_INSTANCE_ID, APP_CODE_1));
    }

    // ===================== getAppStub 路由 =====================

    @Test
    public void getAppStub_localInstanceId_returnLocalAppStub() {
        RegistryImpl registry = newRegistry();
        AppStubLocal stub = newLocalApp(APP_CODE_1);
        registry.bindApp(stub);

        AppStub result = registry.getAppStub("-", APP_CODE_1);

        Assert.assertNotNull(result);
        Assert.assertTrue(result instanceof AppStubLocal);
        Assert.assertEquals(result, stub);
    }

    @Test
    public void getAppStub_remoteInstanceId_returnRemoteAppStub() {
        RegistryImpl registry = newRegistry();
        registry.addRemoteInstance(newRemoteInstance(REMOTE_INSTANCE_ID, APP_CODE_1));

        AppStub result = registry.getAppStub(REMOTE_INSTANCE_ID, APP_CODE_1);

        Assert.assertNotNull(result);
        Assert.assertTrue(result instanceof AppStubRemote);
    }

    @Test
    public void getAppStub_localInstanceIdUnknownCode_returnNull() {
        RegistryImpl registry = newRegistry();

        Assert.assertNull(registry.getAppStub("-", APP_CODE_1));
    }

    @Test
    public void getAppStub_remoteInstanceIdUnknownCode_returnNull() {
        RegistryImpl registry = newRegistry();
        registry.addRemoteInstance(newRemoteInstance(REMOTE_INSTANCE_ID, APP_CODE_1));

        Assert.assertNull(registry.getAppStub(REMOTE_INSTANCE_ID, APP_CODE_2));
    }

    // ===================== start 与 getLocalInstance =====================

    @Test
    public void getLocalInstance_calledTwice_returnSameInstance() {
        RegistryImpl registry = newRegistryWithConfig();

        InstanceInfo first = registry.getLocalInstance();
        InstanceInfo second = registry.getLocalInstance();

        Assert.assertSame(first, second);
        Assert.assertEquals(first.getId(), "-");
        Assert.assertEquals(first.getHost(), "localhost");
    }

    @Test
    public void getLocalInstance_appMetas_matchLocalApps() {
        RegistryImpl registry = newRegistryWithConfig();
        registry.bindApp(newLocalApp(APP_CODE_1));
        registry.bindApp(newLocalApp(APP_CODE_2));

        List<AppMeta> appMetas = registry.getLocalInstance().getAppMetas();

        Assert.assertEquals(appMetas.size(), 2);
        boolean hasApp1 = appMetas.stream().anyMatch(m -> m.getApp().code.equals(APP_CODE_1));
        boolean hasApp2 = appMetas.stream().anyMatch(m -> m.getApp().code.equals(APP_CODE_2));
        Assert.assertTrue(hasApp1);
        Assert.assertTrue(hasApp2);
    }

    // ===================== 辅助方法 =====================

    private RegistryImpl newRegistry() {
        RegistryImpl registry = new RegistryImpl();
        setField(registry, "logger", newLoggerStub());
        return registry;
    }

    private RegistryImpl newRegistryWithConfig() {
        RegistryImpl registry = newRegistry();
        setField(registry, "configAdmin", newConfigAdminStub(7900));
        return registry;
    }

    private AppStubLocal newLocalApp(String appCode) {
        return new StubLocalApp(appCode);
    }

    private InstanceInfo newRemoteInstance(String instanceId, String... appCodes) {
        return newRemoteInstance(instanceId, "remote-host", 7900, appCodes);
    }

    private InstanceInfo newRemoteInstance(String instanceId, String host, int port, String... appCodes) {
        InstanceInfo info = new InstanceInfo();
        info.setId(instanceId);
        info.setHost(host);
        info.setPort(port);
        info.setContextPath("/qingzhou");
        info.setDomain("remote-domain");
        info.setPlatformVersion("version1.0");
        for (String code : appCodes) {
            AppMeta meta = new AppMeta();
            App app = new App();
            app.code = code;
            meta.setApp(app);
            info.getAppMetas().add(meta);
        }
        return info;
    }

    private static void setField(Object target, String name, Object value) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static Logger newLoggerStub() {
        return newLoggerStub(warning -> {});
    }

    private static Logger newLoggerStub(Consumer<String> onWarning) {
        return (Logger) Proxy.newProxyInstance(
                RegistryImplTest.class.getClassLoader(),
                new Class<?>[]{Logger.class},
                (proxy, method, args) -> {
                    if ("warn".equals(method.getName())) onWarning.accept((String) args[0]);
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class) return false;
                    return null;
                });
    }

    private static ConfigurationAdmin newConfigAdminStub(int port) {
        return (ConfigurationAdmin) Proxy.newProxyInstance(
                RegistryImplTest.class.getClassLoader(),
                new Class<?>[]{ConfigurationAdmin.class},
                (proxy, method, args) -> {
                    if ("getConfiguration".equals(method.getName())) {
                        return newConfigurationStub(port);
                    }
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class) return false;
                    if (rt == int.class) return 0;
                    return null;
                });
    }

    private static Configuration newConfigurationStub(int port) {
        return (Configuration) Proxy.newProxyInstance(
                RegistryImplTest.class.getClassLoader(),
                new Class<?>[]{Configuration.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getProperties".equals(name)) {
                        Dictionary<String, Object> props = new Hashtable<>();
                        props.put("port", String.valueOf(port));
                        return props;
                    }
                    if ("getPid".equals(name)) return "qingzhou-http-server";
                    if ("getFactoryPid".equals(name)) return null;
                    if ("getBundleLocation".equals(name)) return null;
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class) return false;
                    if (rt == int.class) return 0;
                    return null;
                });
    }

    private static class StubLocalApp implements AppStubLocal {
        private final AppMeta appMeta;

        StubLocalApp(String appCode) {
            App app = new App();
            app.code = appCode;
            this.appMeta = new AppMeta();
            this.appMeta.setApp(app);
        }

        @Override
        public AppMeta getAppMeta() {
            return appMeta;
        }

        @Override
        public void invokeApp(RequestImpl request) {
        }

        @Override
        public AppContext getAppContext() {
            return null;
        }
    }
}
