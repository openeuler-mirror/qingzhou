package qingzhou.registry.monitor;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.monitor.api.Metric;
import qingzhou.registry.Registry;

public class RemoteMetricsProviderTest {

    // 无远端实例时不得触碰通信协作者与线程池：二者未初始化即不外连的证据。
    // 无实例与无失败时仍恒定导出这两条与远端无关的指标（新鲜度、失败计数），此处一并钉住
    @Test
    public void noRemoteInstances_collectMetrics_noRemoteAccess() throws Exception {
        RemoteMetricsProvider provider = new RemoteMetricsProvider();
        setField(provider, "registry", registryStub(Collections.emptyList()));
        Set<String> names = new TreeSet<>();
        for (Metric metric : provider.collectMetrics()) names.add(metric.getName());
        Assert.assertEquals(names, new TreeSet<>(Arrays.asList(
                "remote_metrics_age_seconds", "remote_metrics_errors_total")));
    }

    private static Registry registryStub(List<String> instances) {
        return (Registry) Proxy.newProxyInstance(
                RemoteMetricsProviderTest.class.getClassLoader(), new Class<?>[]{Registry.class},
                (proxy, method, args) -> {
                    if ("getAllRemoteInstances".equals(method.getName())) return instances;
                    Class<?> type = method.getReturnType();
                    if (type == long.class) return 0L;
                    if (type == int.class) return 0;
                    if (type == boolean.class) return false;
                    return null;
                });
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
