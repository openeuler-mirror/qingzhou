package qingzhou.shell;

import java.util.Map;

/**
 * 只读命令执行契约与对外约定值：
 * 执行——固定 argv 直启（永不经过 shell，元字符没有解释路径）、关闭 stdin、超时 kill、
 * 输出截断、并发闸；中心本地实例与 agent 端点共用同一实现，安全口径只此一处。
 * 约定值——{@link #METRIC_PROVIDER_ID} 是本 bundle 指标出口标识，{@link #REMOTE_SHELL_URI}
 * 是 agent 端点路径（中心下发侧与 agent 接收侧共用，避免两处各存一份而漂移）。
 */
public interface ShellService {
    // 本 bundle 全部 MetricProvider 共用的出口标识：组件声明须一致，分叉即同名序列在渲染边界被拦
    String METRIC_PROVIDER_ID = "shell";

    String REMOTE_SHELL_URI = "/shell";

    /**
     * agent 端点的统一执行入口：内建命令取本地固定 argv，内建外按中心授权的 argv/超时构造，
     * 执行前统一危险校验，再执行。裁决仍在执行点完成。
     */
    ShellResult execute(Map<?, ?> request) throws Exception;
}
