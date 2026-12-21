package qingzhou.registry.monitor;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.osgi.service.component.annotations.*;
import qingzhou.api.FieldType;
import qingzhou.dto.RequestImpl;
import qingzhou.dto.ResponseImpl;
import qingzhou.dto.meta.*;
import qingzhou.logger.Logger;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;
import qingzhou.registry.*;
import qingzhou.registry.impl.AppStates;

/**
 * 本地应用监视数据（Monitor SPI）的指标出口：后台按轮调用各应用 monitor 动作，出口只读快照，
 * 采集时延不进入抓取端。仅数值型监视项出 monitor_value 样本，字段的显示名与说明随样本以 label 带出。
 */
@Component(property = MetricProvider.PROVIDER_ID + "=app")
public class AppMonitorMetrics extends SnapshotPoller<AppMonitorMetrics.Target> implements MetricProvider {
    // 可监视目标约 27 个（10 个应用的 Monitor 实现，扣除分页型）。本地调用无超时兜底，
    // 无响应的动作会把线程占到它自己的 socket 超时为止（应用侧 HTTP 默认读超时 10 分钟），
    // 且 cancel 打不断阻塞读；单个应用的全部模型可能同时卡死（如 zookeeper 4 个模型共用 admin server）。
    // 故此处留出冗余：一个应用整体卡死最多占用 4 条，其余目标仍有线程可用。
    private static final int COLLECT_THREADS = 8;

    @Reference
    private Registry registry;
    @Reference
    private Logger logger;
    @Reference
    private I18nService i18nService;

    // 采集失败按阶段计数：抓取是只读观测面，单目标失败不得打断整次抓取，失败以 counter 暴露而非静默
    private final Map<String, AtomicLong> errors = new ConcurrentHashMap<>();
    // 仅保留失败目标：key -> 上次失败的目标与连续次数，仅轮询线程读写；未出现的目标随每轮重建丢弃
    private Map<String, Failure> failuresByTarget = Collections.emptyMap();

    @Activate
    public void activate() {
        start(COLLECT_THREADS, "qz-app-metrics", logger);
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
    protected List<Target> targets() {
        List<Target> targets = new ArrayList<>();
        Map<String, Failure> currentFailures = new HashMap<>();
        for (String app : registry.getAllLocalApps()) {
            AppStubLocal stub = registry.getLocalApp(app);
            if (stub == null) continue; // 并发契约：应用可能在枚举期间被卸载
            App appMeta = stub.getAppMeta().getApp();
            // 非 running 的应用不监视：与应用中心徽标同一判定（未安装 / 目标进程没在跑），
            // 这类应用的动作只会返回失败或空数据，采集成败与样本都无意义
            if (!AppStates.isRunning(appMeta, stub)) continue;
            for (Model model : appMeta.models) {
                // 只有实现了 Monitor 且声明了监视字段的模型才有监视数据
                boolean isMonitorable = model.actions.stream().anyMatch(action -> Constants.ACTION_CODE_MONITOR.equals(action.code))
                        && model.fields.stream().anyMatch(field -> field.field_type == FieldType.monitor);
                // TODO 分页模式（记录型）的模型暂不采集，直接跳过：记录型需按 id 逐条取数，分页实现评估后再开启
                boolean isPageable = model.actions.stream().anyMatch(action -> Constants.ACTION_CODE_PAGE.equals(action.code));
                if (isMonitorable && !isPageable) {
                    Target target = new Target(app, model, stub, false);
                    Failure failure = failuresByTarget.get(target.key);
                    if (failure != null && target.equals(failure.target)) {
                        currentFailures.put(target.key, failure);
                    }
                    targets.add(target);
                }
            }
        }
        failuresByTarget = currentFailures;
        return targets;
    }

    @Override
    boolean canSwitch(Target target) {
        return target.instance instanceof String;
    }

    @Override
    Target currentTarget(Target target, boolean refresh) {
        AppStubLocal stub = registry.getLocalApp(target.app);
        if (stub != target.stub || !AppStates.isRunning(stub.getAppMeta().getApp(), stub)) return null;
        return new Target(target.app, target.model, stub, refresh);
    }

    @Override
    protected Set<Metric> collect(Target target) {
        // 后台定时任务调用，此处无法获取登录身份信息
        RequestImpl request = new RequestImpl();
        request.setApp(target.app);
        request.setModel(target.model.code);
        request.setAction(Constants.ACTION_CODE_MONITOR);
        try {
            // 应用过滤器可能阻塞，执行模型前复核本轮是否仍需要这次调用。
            target.stub.invokeApp(request, () -> isCollecting(target)
                    && target.equals(currentTarget(target, true)) && isCollecting(target));
        } catch (Throwable e) {
            failed("invoke", target);
            logger.warn("failed to collect monitoring data of " + target + ": " + e.getMessage());
            return Collections.emptySet();
        }

        ResponseImpl response = request.getResponse();
        if (!response.isSuccess()) {
            failed("response", target);
            return Collections.emptySet();
        }
        Object data = response.getData();
        if (!(data instanceof Map)) return Collections.emptySet(); // 应用未提供监视数据

        Set<Metric> metrics = new HashSet<>();
        Map<?, ?> values = (Map<?, ?>) data;
        for (ModelField field : target.model.fields) {
            if (field.field_type != FieldType.monitor) continue;
            Object value = values.get(field.code);
            if (value == null) continue;
            Double number = toNumber(String.valueOf(value));
            if (number != null) {
                metrics.add(sample(target, field, number));
            }
        }
        return metrics;
    }

    @Override
    void onCollected(Target target, boolean isSuccess) {
        if (isSuccess && !target.isFailed) {
            failuresByTarget.remove(target.key);
            return;
        }
        Failure previous = failuresByTarget.get(target.key);
        long count = previous != null && target.equals(previous.target) ? previous.count + 1 : 1;
        failuresByTarget.put(target.key, new Failure(target, count));
    }

    @Override
    protected Set<Metric> additionalMetrics(int targetCount) {
        Set<Metric> metrics = new HashSet<>();
        metrics.add(Metric.of("monitor_targets", targetCount, Metric.Type.GAUGE));
        errors.forEach((stage, count) -> metrics.add(Metric.of("monitor_errors_total", count.get(),
                Metric.Type.COUNTER, Collections.singletonMap("stage", stage))));
        // 同轮其他模型可能已确认实例发生变化，不把上一个实例的失败次数发布给新实例。
        failuresByTarget.values().removeIf(failure -> !failure.target.equals(currentTarget(failure.target, false)));
        failuresByTarget.forEach((key, failure) -> metrics.add(Metric.of("monitor_target_failures", failure.count,
                Metric.Type.GAUGE, Collections.singletonMap("target", key))));
        return metrics;
    }

    @Override
    protected String ageMetricName() {
        return "monitor_age_seconds";
    }

    @Override
    protected String errorsMetricName() {
        return "monitor_collect_timeouts_total";
    }

    // 非数值监视项（路径、版本、标志等）不导出：Prometheus 无字符串样本
    private static Double toNumber(String value) {
        try {
            double number = Double.parseDouble(value);
            return Double.isFinite(number) ? number : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Metric sample(Target target, ModelField field, double value) {
        Map<String, String> labels = new HashMap<>();
        labels.put("app", target.app);
        labels.put("model", target.model.code);
        labels.put("field", field.code);
        // 字段显示名与说明来自应用元数据；抓取无请求语言上下文，取元数据的默认语言
        labels.put("field_name", localized(field.name));
        return Metric.of("monitor_value", value, Metric.Type.GAUGE, labels);
    }

    private String localized(String[] text) {
        String value = i18nService.getI18n(text, null);
        return value == null ? "" : value; // 同一指标族的 label 集须固定，无文案时留空值
    }

    private void failed(String stage, Target target) {
        errors.computeIfAbsent(stage, key -> new AtomicLong()).incrementAndGet();
        target.isFailed = true;
    }

    private static String targetKey(String app, Model model) {
        return app + "/" + model.code;
    }

    private static final class Failure {
        final Target target;
        final long count;

        private Failure(Target target, long count) {
            this.target = target;
            this.count = count;
        }
    }

    static final class Target {
        final String app;
        final Model model;
        final String key;
        final AppStubLocal stub;
        final Object instance;
        boolean isFailed;

        Target(String app, Model model, AppStubLocal stub, boolean refresh) {
            this.app = app;
            this.model = model;
            this.key = targetKey(app, model);
            this.stub = stub;
            String selected = stub.monitorTarget(model, refresh);
            // 普通探测型应用按进程区分，多实例应用以模型实际选中的目标为准。
            this.instance = selected == null && stub.getAppMeta().getApp().detectionEnabled
                    ? stub.getAppContext().getDetectedPid() : selected;
        }

        @Override
        public boolean equals(Object obj) {
            if (!(obj instanceof Target)) return false;
            Target other = (Target) obj;
            return stub == other.stub && key.equals(other.key) && Objects.equals(instance, other.instance);
        }

        @Override
        public int hashCode() {
            return Objects.hash(System.identityHashCode(stub), key, instance);
        }

        @Override
        public String toString() {
            return key;
        }
    }
}
