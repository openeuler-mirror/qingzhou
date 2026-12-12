package qingzhou.registry.monitor;

import java.nio.charset.StandardCharsets;
import java.util.*;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import qingzhou.crypto.EpochKeyRotatingCipher;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.http.client.HttpClient;
import qingzhou.http.client.HttpMethod;
import qingzhou.http.client.Response;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;
import qingzhou.monitor.api.Metrics;
import qingzhou.registry.AgentDomainService;
import qingzhou.registry.Constants;
import qingzhou.registry.Registry;

/**
 * 跨实例指标出口：后台按轮抓取各远端实例，出口只读快照，抓取时延不再进入抓取端；
 * 数据新鲜度上限为轮询间隔加单轮预算。声明非 Local，agent 快照按属性过滤掉本出口。
 */
@Component(property = {
        MetricProvider.PROVIDER_ID + "=remote",
        MetricProvider.PROVIDER_LOCAL + "=false"})
public class RemoteMetricsProvider extends SnapshotPoller<String> implements MetricProvider {
    // 实例数上限见 Register.MAX_REMOTE_INSTANCES；固定池避免按实例数无上限建线程
    private static final int FETCH_THREADS = 5;
    // 并发抓取时单个不可达实例不得拖住整次汇总
    private static final int FETCH_TIMEOUT_MILLIS = 3000;

    @Reference
    private Registry registry;
    @Reference
    private AgentDomainService agentDomainService;
    @Reference
    private Json json;
    @Reference
    private HttpClient httpClient;
    @Reference
    private Logger logger;

    @Activate
    public void activate() {
        start(FETCH_THREADS, "qz-remote-metrics", logger);
    }

    @Deactivate
    public void deactivate() {
        stop();
    }

    @Override
    public Set<Metric> collectMetrics() {
        return snapshotMetrics();
    }

    @Override
    protected List<String> targets() {
        return registry.getAllRemoteInstances();
    }

    @Override
    protected Set<Metric> collect(String instanceId) {
        Map<String, Set<Metric>> byProvider = fetch(instanceId).getMetricsByProvider();
        Set<Metric> metrics = new HashSet<>();
        for (Map.Entry<String, Set<Metric>> entry : byProvider.entrySet()) {
            for (Metric source : entry.getValue()) {
                Map<String, String> labels = new LinkedHashMap<>(source.getLabels());
                labels.put("instance", instanceId);
                // provider 维度不带在 Metric 里，并入 name 才能在渲染后区分来源
                // 示例：qingzhou_remote_jvm_memory_used{provider="remote",instance="<instanceId>",...}
                metrics.add(Metric.of(entry.getKey() + "_" + source.getName(),
                        source.getValue(), source.getType(), labels));
            }
        }
        return metrics;
    }

    @Override
    protected String ageMetricName() {
        return "remote_metrics_age_seconds";
    }

    @Override
    protected String errorsMetricName() {
        return "remote_metrics_errors_total";
    }

    private Metrics fetch(String instanceId) {
        try {
            InstanceInfo instance = registry.getRemoteInstance(instanceId);
            if (instance == null) { // 并发契约：健康检查可能在枚举期间移除实例
                throw new IllegalArgumentException("unknown instance");
            }

            String protocol = instance.isSslEnabled() ? "https" : "http";
            String url = protocol + "://" + instance.getHost() + ":" + instance.getPort()
                    + instance.getContextPath() + "/agent" + Constants.REMOTE_METRICS_URI;

            EpochKeyRotatingCipher cipher = agentDomainService.getInstanceCipher(
                    instance.getDomain(), instance.getInstanceSecret());
            byte[] aad = agentDomainService.aadForAgent(instance.getId(), Constants.REMOTE_METRICS_URI);
            // 端点要求非空请求体：全量快照无输入参数，发固定占位
            byte[] encrypted = cipher.encrypt("{}".getBytes(StandardCharsets.UTF_8), aad);
            Response response = httpClient.send(httpClient.buildRequest(url)
                    .trustAllCertificates() // 受控内网降级：跳过注册中心自签证书校验，需 allow_ssl_trust_all=true
                    .connectTimeout(FETCH_TIMEOUT_MILLIS)
                    .readTimeout(FETCH_TIMEOUT_MILLIS)
                    .method(HttpMethod.POST)
                    .body(encrypted));
            if (response.getStatus() != 200) {
                throw new IllegalStateException("remote metrics failed [" + response.getStatus() + "]");
            }

            byte[] decrypted = cipher.decrypt(response.getBody(), agentDomainService.responseAad(aad));
            return json.fromJson(new String(decrypted, StandardCharsets.UTF_8), Metrics.class);
        } catch (Exception e) {
            throw new IllegalStateException("remote fetch failed: " + instanceId, e);
        }
    }
}
