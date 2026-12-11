package qingzhou.registry.monitor;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import org.osgi.service.component.annotations.*;
import qingzhou.crypto.EpochKeyRotatingCipher;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.http.client.*;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.monitor.api.*;
import qingzhou.registry.*;

/**
 * 跨实例指标出口：后台按轮抓取各远端实例，出口只读快照，抓取时延不再进入抓取端；
 * 数据新鲜度上限为轮询间隔加单轮预算。声明非 Local，agent 快照按属性过滤掉本出口。
 */
@Component(property = {
        MetricProvider.PROVIDER_ID + "=remote",
        MetricProvider.PROVIDER_LOCAL + "=false"})
public class RemoteMetricsProvider implements MetricProvider {
    // 实例数上限见 Register.MAX_REMOTE_INSTANCES；固定池避免按实例数无上限建线程
    private static final int FETCH_THREADS = 5;
    // 并发抓取时单个不可达实例不得拖住整次汇总
    private static final int FETCH_TIMEOUT_MILLIS = 3000;
    // 轮询间隔与单轮预算：预算到期即发布已完成部分，慢实例留给下一轮
    private static final long POLL_INTERVAL_MILLIS = 15_000;
    private static final long POLL_BUDGET_MILLIS = 10_000;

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

    private final AtomicLong failures = new AtomicLong();
    private volatile ThreadPoolExecutor workers;
    private volatile Set<Metric> snapshot = Collections.emptySet();
    private volatile long lastCollectedAt;
    private volatile ScheduledExecutorService poller;

    @Activate
    void activate() {
        // 固定线程数 + 无界队列改为显式池：队列长度用于跳过过载轮次，Executors 工厂不暴露该值
        workers = new ThreadPoolExecutor(FETCH_THREADS, FETCH_THREADS, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), runnable -> {
            Thread thread = new Thread(runnable, "qz-remote-metrics");
            thread.setDaemon(true);
            return thread;
        });
        // 从未发布过快照时按激活时刻起算年龄，避免首个间隔内读数为 0
        lastCollectedAt = System.currentTimeMillis();
        poller = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "qz-remote-metrics-poll");
            thread.setDaemon(true);
            return thread;
        });
        // 固定延迟：上一轮未结束不会叠加下一轮；首轮立即执行，抓取异步，不阻塞激活
        poller.scheduleWithFixedDelay(this::poll, 0L, POLL_INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
    }

    @Deactivate
    void deactivate() {
        if (poller != null) poller.shutdownNow();
        if (workers != null) workers.shutdown();
    }

    @Override
    public Set<Metric> collectMetrics() {
        Set<Metric> metrics = new HashSet<>(snapshot);
        // 快照年龄即远端数据的新鲜度：变旧说明抓取受阻或轮次被跳过，池水位已不进入抓取端
        metrics.add(Metric.of("remote_metrics_age_seconds",
                (System.currentTimeMillis() - lastCollectedAt) / 1000L, Metric.Type.GAUGE));
        metrics.add(Metric.of("remote_metrics_errors_total", failures.get(), Metric.Type.COUNTER));
        return metrics;
    }

    private void poll() {
        ThreadPoolExecutor pool = workers;
        if (pool == null) return;

        try {
            List<String> instances = registry.getAllRemoteInstances();
            if (instances.isEmpty()) {
                snapshot = Collections.emptySet();
                lastCollectedAt = System.currentTimeMillis();
                return;
            }
            // 对端长期不可达时队列只增不减：积压超过一轮容量即跳过，任务不在无界队列里无限堆积
            if (pool.getQueue().size() > FETCH_THREADS * 4) {
                logger.warn("remote metrics fetch backlog " + pool.getQueue().size() + ", skip this round");
                return;
            }

            List<CompletableFuture<Set<Metric>>> tasks = new ArrayList<>(instances.size());
            for (String instanceId : instances) {
                tasks.add(CompletableFuture.supplyAsync(() -> collect(instanceId), pool));
            }

            Set<Metric> merged = new HashSet<>();
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(POLL_BUDGET_MILLIS);
            for (CompletableFuture<Set<Metric>> task : tasks) {
                // 本轮预算只剔除未完成的实例，已完成的结果照常合并
                long remaining = Math.max(0L, deadline - System.nanoTime());
                try {
                    merged.addAll(task.get(remaining, TimeUnit.NANOSECONDS));
                } catch (TimeoutException e) {
                    task.cancel(true);
                    failures.incrementAndGet();
                    logger.warn("remote metrics did not finish within " + POLL_BUDGET_MILLIS + "ms, skipped");
                } catch (ExecutionException e) {
                    // 抓取是只读观测面：单实例失败不得打断整轮，以 counter 暴露而非静默跳过
                    failures.incrementAndGet();
                    logger.warn("remote metrics collect failed: " + e.getCause());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return; // 轮询线程被停用
                }
            }
            snapshot = Collections.unmodifiableSet(merged);
            lastCollectedAt = System.currentTimeMillis();
        } catch (Throwable t) {
            // 定时任务抛出会被调度器取消，整轮异常必须收口
            logger.warn("remote metrics poll failed: " + t);
        }
    }

    private Set<Metric> collect(String instanceId) {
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
