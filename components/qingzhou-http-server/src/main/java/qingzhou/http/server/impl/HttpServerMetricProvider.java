package qingzhou.http.server.impl;

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.component.annotations.ReferenceCardinality;
import org.osgi.service.component.annotations.ReferencePolicy;
import qingzhou.http.server.auth.AuthHandler;
import qingzhou.http.server.auth.AuthManager;
import qingzhou.http.server.auth.TokenService;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;

/**
 * 服务端水位与拒绝口径：许可、配额与来源表都是只借不还即永久劣化的量，
 * 拒绝与超时计数则是劣化已经发生的直接证据。
 */
@Component(property = MetricProvider.PROVIDER_ID + "=http")
public class HttpServerMetricProvider implements MetricProvider {
    private static final String REJECTIONS_DESC = "Requests rejected before the handler, by reason";
    private static final String AUTH_FAILURES_DESC = "Authentication failures, by stage";

    @Reference
    private DispatcherHandler dispatcherHandler;
    @Reference
    private HttpServerImpl httpServer;
    @Reference
    private HandlerManager handlerManager;
    @Reference
    private AuthManager authManager;
    // 登录端点须配置 auth_username 才激活；未配置该端点的实例（如 agent 进程）不应连带失去全部 HTTP 指标
    @Reference(policy = ReferencePolicy.DYNAMIC, cardinality = ReferenceCardinality.OPTIONAL)
    private volatile AuthHandler authHandler;
    @Reference
    private TokenService tokenService;

    @Override
    public Set<Metric> collectMetrics() {
        Set<Metric> metrics = new HashSet<>();
        metrics.add(Metric.of("active_connections", httpServer.activeConnections(), Metric.Type.GAUGE,
                "TCP connections currently open"));
        metrics.add(Metric.of("inflight_requests", dispatcherHandler.inFlightRequests(), Metric.Type.GAUGE,
                "Requests currently holding a concurrency permit"));
        metrics.add(Metric.of("inflight_streams", dispatcherHandler.inFlightStreams(), Metric.Type.GAUGE,
                "Streaming uploads currently holding a concurrency permit"));
        metrics.add(Metric.of("reserved_bytes", dispatcherHandler.reservedBytes(), Metric.Type.GAUGE,
                "Aggregated request-body bytes currently reserved against the memory quota"));
        metrics.add(Metric.of("tracked_sources", dispatcherHandler.trackedSources(), Metric.Type.GAUGE,
                "Remote hosts currently tracked by the per-source limiter"));
        metrics.add(Metric.of("routes", handlerManager.routeCount(), Metric.Type.GAUGE,
                "HTTP routes currently registered"));
        metrics.add(Metric.of("revoked_tokens", tokenService.revokedTokenCount(), Metric.Type.GAUGE,
                "Bearer tokens revoked but not yet expired"));
        metrics.add(Metric.of("locked_sources", authManager.lockedSourceCount(), Metric.Type.GAUGE,
                "Remote hosts currently locked out after authentication failures"));
        AuthHandler loginHandler = authHandler;
        if (loginHandler != null) {
            metrics.add(Metric.of("locked_login_keys", loginHandler.lockedLoginCount(), Metric.Type.GAUGE,
                    "Login keys currently locked out after credential failures"));
        }
        metrics.add(Metric.of("connections_rejected_total", HttpMetrics.connectionRejections(), Metric.Type.COUNTER,
                "TCP connections closed because max_connections was exceeded"));
        for (Map.Entry<String, Long> rejection : HttpMetrics.rejections().entrySet()) {
            metrics.add(Metric.of("rejected_total", rejection.getValue(), Metric.Type.COUNTER,
                    Collections.singletonMap("reason", rejection.getKey()), REJECTIONS_DESC));
        }
        for (Map.Entry<String, Long> failure : HttpMetrics.authFailures().entrySet()) {
            metrics.add(Metric.of("auth_failures_total", failure.getValue(), Metric.Type.COUNTER,
                    Collections.singletonMap("stage", failure.getKey()), AUTH_FAILURES_DESC));
        }
        return metrics;
    }
}
