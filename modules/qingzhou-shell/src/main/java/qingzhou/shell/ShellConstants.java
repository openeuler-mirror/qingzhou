package qingzhou.shell;

/**
 * 本 bundle 对外的两个约定值：指标出口标识与 agent 端点路径。
 * 端点路径由中心下发侧与 agent 接收侧共用，随本 bundle 迁移，避免两处各存一份而漂移。
 */
public interface ShellConstants {
    // 本 bundle 全部 MetricProvider 共用的出口标识：组件声明须一致，分叉即同名序列在渲染边界被拦
    String METRIC_PROVIDER_ID = "shell";

    String REMOTE_SHELL_URI = "/shell";
}
