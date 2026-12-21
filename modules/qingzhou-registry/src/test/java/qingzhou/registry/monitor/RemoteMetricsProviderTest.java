package qingzhou.registry.monitor;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.crypto.EpochKeyRotatingCipher;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.http.client.*;
import qingzhou.http.client.impl.HttpClientImpl;
import qingzhou.json.Json;
import qingzhou.json.impl.JsonImpl;
import qingzhou.logger.Logger;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.Metrics;
import qingzhou.registry.*;
import qingzhou.registry.impl.RegistryImpl;

public class RemoteMetricsProviderTest {

    // 无远端实例时不得触碰通信协作者与线程池：二者未初始化即不外连的证据。
    // 无实例与无失败时仍恒定导出这两条与远端无关的指标（新鲜度、失败计数），此处一并钉住
    @Test
    public void noRemoteInstances_collectMetrics_noRemoteAccess() throws Exception {
        RemoteMetricsProvider provider = new RemoteMetricsProvider();
        setField(provider, "registry", new RegistryImpl());
        Set<String> names = new TreeSet<>();
        for (Metric metric : provider.collectMetrics()) names.add(metric.getName());
        Assert.assertEquals(names, new TreeSet<>(Arrays.asList(
                "remote_metrics_age_seconds", "remote_metrics_errors_total")));
    }

    @Test(timeOut = 120_000)
    public void slowAgent_reregisteredWithSameId_waitsForOldRequestWhileOtherAgentUpdates() throws Exception {
        Logger logger = stub(Logger.class, (proxy, method, args) -> false);
        Registry registry = new RegistryImpl();
        setField(registry, "logger", logger);
        registry.addRemoteInstance(agent("A", 7901));
        registry.addRemoteInstance(agent("B", 7902));

        JsonImpl json = new JsonImpl();
        json.init();
        CompletableFuture<Integer> oldReply = new CompletableFuture<>();
        List<String> requestsToA = new CopyOnWriteArrayList<>();
        RemoteMetricsProvider provider = new RemoteMetricsProvider();
        setField(provider, "registry", registry);
        setField(provider, "logger", logger);
        setField(provider, "json", json);
        setField(provider, "httpClient", agents(json, oldReply, requestsToA));
        // 只替换传输与密文封装，保留生产的地址查询、快照解析和实例标签合并。
        EpochKeyRotatingCipher cipher = stub(EpochKeyRotatingCipher.class, (proxy, method, args) -> args[0]);
        setField(provider, "agentDomainService", stub(AgentDomainService.class, (proxy, method, args) ->
                "getInstanceCipher".equals(method.getName()) ? cipher : new byte[0]));

        provider.activate();
        try {
            for (int round = 1; round <= 5; round++) {
                assertSnapshot(provider, round, null);
                Assert.assertEquals(requestsToA, Collections.singletonList(url(7901)));
                if (round == 1) registry.getRemoteInstance("A").refreshTime();
                if (round == 2) registry.addRemoteInstance(agent("A", 7903));
            }
            oldReply.complete(99);
            assertSnapshot(provider, 6, 42.0);
            Assert.assertEquals(requestsToA, Arrays.asList(url(7901), url(7903)));
        } finally {
            oldReply.complete(99);
            provider.deactivate();
        }
    }

    private static void assertSnapshot(RemoteMetricsProvider provider, int round, Double expectedA)
            throws InterruptedException {
        while (true) {
            Set<Metric> snapshot = provider.collectMetrics();
            Map<String, Double> values = snapshot.stream().filter(m -> "app_sequence".equals(m.getName()))
                    .collect(Collectors.toMap(m -> m.getLabels().get("instance"), Metric::getValue));
            Assert.assertFalse(values.containsValue(99.0), "已超时的旧响应进入快照");
            if (values.getOrDefault("B", 0.0) >= round) {
                Assert.assertEquals(values.get("B"), Double.valueOf(round));
                Assert.assertEquals(values.get("A"), expectedA);
                Assert.assertTrue(snapshot.stream().anyMatch(m -> "remote_metrics_errors_total".equals(m.getName())
                        && m.getValue() == 1), "仅首轮旧请求应计为超时");
                return;
            }
            Thread.sleep(50);
        }
    }

    private static InstanceInfo agent(String id, int port) {
        InstanceInfo agent = new InstanceInfo();
        agent.setId(id);
        agent.setDomain("test");
        agent.setInstanceSecret(UUID.randomUUID().toString());
        agent.setHost("127.0.0.1");
        agent.setPort(port);
        agent.setPlatformVersion("test");
        return agent;
    }

    private static String url(int port) {
        return "http://127.0.0.1:" + port + "/agent" + Constants.REMOTE_METRICS_URI;
    }

    private static HttpClient agents(Json json, CompletableFuture<Integer> oldReply, List<String> requestsToA) {
        AtomicInteger sequence = new AtomicInteger();
        Map<Request, String> urls = new ConcurrentHashMap<>();
        HttpClient builder = new HttpClientImpl();
        return stub(HttpClient.class, (proxy, method, args) -> {
            if ("buildRequest".equals(method.getName())) {
                String url = (String) args[0];
                Request request = builder.buildRequest(url);
                urls.put(request, url);
                return request;
            }
            String url = urls.remove(args[0]);
            int value;
            if (url(7902).equals(url)) {
                value = sequence.incrementAndGet();
            } else {
                requestsToA.add(url);
                value = url(7901).equals(url) ? oldReply.join() : 42;
            }
            Metrics metrics = new Metrics();
            Metric sample = Metric.of("sequence", value, Metric.Type.GAUGE);
            metrics.setMetricsByProvider(Collections.singletonMap("app", Collections.singleton(sample)));
            byte[] body = json.toJson(metrics).getBytes(StandardCharsets.UTF_8);
            return stub(Response.class, (response, accessor, params) ->
                    "getStatus".equals(accessor.getName()) ? 200 : body);
        });
    }

    private static <T> T stub(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
