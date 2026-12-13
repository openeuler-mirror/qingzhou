package qingzhou.monitor;

import org.osgi.service.component.annotations.*;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.logger.Logger;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;

/**
 * 实时出口：无 target 绑定全部 MetricProvider（含 remote 出口），各来源并行采集并共用一段等待预算，
 * 单家阻塞或抛错只丢该家的序列，不把整段 exposition 拖成超时或 500。
 */
@Component(property = {HttpHandler.HANDLE_PATH + "=/metrics"})
public class MonitorHandler implements HttpHandler {
    // 单个来源的采集时限：应用或远程实例无响应时，不能让一次采集停住；实时出口与历史采集同口径
    public static final long PROVIDER_TIMEOUT_MILLIS = 10_000;

    private final Map<MetricProvider, String> providers = new ConcurrentHashMap<>();

    @Reference
    private Logger logger;

    private ExecutorService workers;

    @Reference(policy = ReferencePolicy.DYNAMIC, cardinality = ReferenceCardinality.MULTIPLE)
    protected void bindMetricProvider(MetricProvider provider, Map<String, Object> properties) {
        Object id = properties.get(MetricProvider.PROVIDER_ID);
        providers.put(provider, (String) id);
    }

    protected void unbindMetricProvider(MetricProvider provider) {
        providers.remove(provider);
    }

    @Activate
    void start() {
        workers = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "qz-metrics-scrape");
            thread.setDaemon(true);
            return thread;
        });
    }

    @Deactivate
    void stop() {
        if (workers != null) workers.shutdownNow();
    }

    @Override
    public void handle(HttpRequest request, HttpResponse response) {
        // 先全部投递再统一收取：慢来源不影响其它来源执行，总等待时间由一次预算封顶
        Map<Future<Set<Metric>>, String> pending = new LinkedHashMap<>();
        for (Map.Entry<MetricProvider, String> entry : providers.entrySet()) {
            try {
                pending.put(workers.submit(entry.getKey()::collectMetrics), entry.getValue());
            } catch (RejectedExecutionException e) {
                // 停用中的来源不参与本轮：与 provider 未注册同义
            }
        }

        Map<String, Set<Metric>> byProvider = new LinkedHashMap<>();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PROVIDER_TIMEOUT_MILLIS);
        for (Map.Entry<Future<Set<Metric>>, String> entry : pending.entrySet()) {
            // 已完成的任务不受剩余预算影响，预算只剔除仍在执行的来源
            long remaining = Math.max(0L, deadline - System.nanoTime());
            try {
                Set<Metric> collected = entry.getKey().get(remaining, TimeUnit.NANOSECONDS);
                if (collected != null) {
                    byProvider.computeIfAbsent(entry.getValue(), key -> new LinkedHashSet<>()).addAll(collected);
                }
            } catch (TimeoutException e) {
                entry.getKey().cancel(true);
                logger.warn("metrics provider [" + entry.getValue() + "] did not finish within "
                        + PROVIDER_TIMEOUT_MILLIS + "ms, skipped");
            } catch (ExecutionException e) {
                logger.warn("failed to collect metrics of provider " + entry.getValue() + ": " + e.getCause());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break; // 请求线程被中断：以已收取的来源渲染，不再继续等待
            }
        }

        qingzhou.monitor.api.Metrics metrics = new qingzhou.monitor.api.Metrics();
        metrics.setMetricsByProvider(byProvider);
        String lang = request.getParameter("lang");
        response.contentType(PrometheusFormat.CONTENT_TYPE).send(PrometheusFormat.render(metrics, lang));
    }
}
