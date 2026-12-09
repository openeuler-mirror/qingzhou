package qingzhou.registry.impl;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.osgi.service.component.annotations.*;
import qingzhou.common.Configs;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;
import qingzhou.registry.Registry;

/**
 * 远端实例健康检查与注册口径：定时剔除心跳超时的实例，并按新登记/续期/超时/拒绝原因上报注册结果。
 * 计数器唯一真源，Register 只调用 recordNew/recordRenewed/reject 写入。
 */
@Component(configurationPid = "qingzhou-registry", configurationPolicy = ConfigurationPolicy.REQUIRE,
        property = MetricProvider.PROVIDER_ID + "=registry")
public class RegistrationMonitor implements MetricProvider {
    @Reference
    private Registry registry;

    private Timer timer;
    private long timeoutMillis;

    // 健康检查自身的时间口径：固定延迟任务被拖慢只会让过期实例长期滞留，剔除计数看不出这一滞后
    private volatile long lastHealthCheckAt;
    private volatile long lastHealthCheckMillis;

    // 注册结果口径：成功按新登记/续期分列，拒绝按原因分列，超时剔除单列
    private final AtomicLong newInstances = new AtomicLong();
    private final AtomicLong renewedInstances = new AtomicLong();
    private final AtomicLong expiredInstances = new AtomicLong();
    private final Map<String, AtomicLong> rejections = new ConcurrentHashMap<>();

    @Activate
    public void start(Map<String, String> config) {
        Configs configs = new Configs(config);
        long healthCheckIntervalMillis = 1000L * configs.atLeast("health_check_interval_seconds", 1, 6);
        long expireTimeoutMillis = 1000L * configs.atLeast("expire_timeout_seconds", 5, 12);
        timeoutMillis = expireTimeoutMillis;
        // 视为「本轮尚未完成」的计时起点：积压期越长，该值越大
        lastHealthCheckAt = System.currentTimeMillis();
        timer = new Timer("registry-health-check");
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                long startedAt = System.currentTimeMillis();
                Set<String> toRemove = new HashSet<>();
                for (String next : registry.getAllRemoteInstances()) {
                    InstanceInfo remoteInstance = registry.getRemoteInstance(next);
                    if (remoteInstance != null
                            && remoteInstance.getRefreshTime() + expireTimeoutMillis < System.currentTimeMillis()) {
                        toRemove.add(next);
                    }
                }
                toRemove.forEach(registry::removeRemoteInstance);
                expiredInstances.addAndGet(toRemove.size());
                lastHealthCheckAt = System.currentTimeMillis();
                lastHealthCheckMillis = lastHealthCheckAt - startedAt;
            }
        }, healthCheckIntervalMillis, healthCheckIntervalMillis);
    }

    @Deactivate
    public void stop() {
        if (timer != null) {
            timer.cancel();
        }
    }

    void recordNew() {
        newInstances.incrementAndGet();
    }

    void recordRenewed() {
        renewedInstances.incrementAndGet();
    }

    void reject(String reason) {
        rejections.computeIfAbsent(reason, key -> new AtomicLong()).incrementAndGet();
    }

    @Override
    public Set<Metric> collectMetrics() {
        Set<Metric> metrics = new HashSet<>();
        metrics.add(Metric.of("register_total", newInstances.get(), Metric.Type.COUNTER,
                Collections.singletonMap("type", "new"), "Instance registrations handled, by type"));
        metrics.add(Metric.of("register_total", renewedInstances.get(), Metric.Type.COUNTER,
                Collections.singletonMap("type", "renew"), "Instance registrations handled, by type"));
        metrics.add(Metric.of("instances_expired_total", expiredInstances.get(), Metric.Type.COUNTER,
                "Remote instances evicted because their heartbeat timed out"));
        metrics.add(Metric.of("remote_instances_stale", staleInstances(), Metric.Type.GAUGE,
                "Remote instances whose last heartbeat already exceeds the configured timeout"));
        metrics.add(Metric.of("health_check_age_seconds", healthCheckAgeSeconds(), Metric.Type.GAUGE,
                "Seconds since the last completed remote-instance health check round"));
        metrics.add(Metric.of("health_check_round_millis", lastHealthCheckMillis, Metric.Type.GAUGE,
                "Duration of the last remote-instance health check round"));
        for (Map.Entry<String, AtomicLong> rejection : rejections.entrySet()) {
            metrics.add(Metric.of("register_rejected_total", rejection.getValue().get(), Metric.Type.COUNTER,
                    Collections.singletonMap("reason", rejection.getKey()), "Registrations rejected, by reason"));
        }
        return metrics;
    }

    // 只读遍历注册表：剔除滞后时该值会持续大于 0，比累计剔除数更早暴露问题
    private long staleInstances() {
        long now = System.currentTimeMillis();
        long stale = 0;
        for (String instanceId : registry.getAllRemoteInstances()) {
            InstanceInfo instance = registry.getRemoteInstance(instanceId);
            if (instance != null && instance.getRefreshTime() + timeoutMillis < now) stale++;
        }
        return stale;
    }

    private long healthCheckAgeSeconds() {
        return (System.currentTimeMillis() - lastHealthCheckAt) / 1000L;
    }
}
