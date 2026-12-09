package qingzhou.http.server.impl;

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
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

    @Reference
    private DispatcherHandler dispatcherHandler;
    @Reference
    private HttpServerImpl httpServer;
    @Reference
    private HandlerManager handlerManager;
    @Reference
    private AuthManager authManager;
    @Reference
    private volatile AuthHandler authHandler;
    @Reference
    private TokenService tokenService;

    @Override
    public Set<Metric> collectMetrics() {
        Set<Metric> metrics = new HashSet<>();
        metrics.add(Metric.of("active_connections", httpServer.activeConnections(), Metric.Type.GAUGE));
        metrics.add(Metric.of("inflight_requests", dispatcherHandler.inFlightRequests(), Metric.Type.GAUGE));
        metrics.add(Metric.of("inflight_streams", dispatcherHandler.inFlightStreams(), Metric.Type.GAUGE));
        metrics.add(Metric.of("reserved_bytes", dispatcherHandler.reservedBytes(), Metric.Type.GAUGE));
        metrics.add(Metric.of("tracked_sources", dispatcherHandler.trackedSources(), Metric.Type.GAUGE));
        metrics.add(Metric.of("routes", handlerManager.routeCount(), Metric.Type.GAUGE));
        metrics.add(Metric.of("revoked_tokens", tokenService.revokedTokenCount(), Metric.Type.GAUGE));
        metrics.add(Metric.of("locked_sources", authManager.lockedSourceCount(), Metric.Type.GAUGE));
        metrics.add(Metric.of("locked_login_keys", authHandler.lockedLoginCount(), Metric.Type.GAUGE));
        metrics.add(Metric.of("connections_rejected_total", HttpMetrics.connectionRejections(), Metric.Type.COUNTER));
        for (Map.Entry<String, Long> rejection : HttpMetrics.rejections().entrySet()) {
            metrics.add(Metric.of("rejected_total", rejection.getValue(), Metric.Type.COUNTER,
                    Collections.singletonMap("reason", rejection.getKey())));
        }
        for (Map.Entry<String, Long> failure : HttpMetrics.authFailures().entrySet()) {
            metrics.add(Metric.of("auth_failures_total", failure.getValue(), Metric.Type.COUNTER,
                    Collections.singletonMap("stage", failure.getKey())));
        }
        return metrics;
    }
}
