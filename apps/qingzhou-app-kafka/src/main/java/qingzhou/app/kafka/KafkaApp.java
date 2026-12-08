package qingzhou.app.kafka;

import qingzhou.api.AppContext;
import qingzhou.api.QingzhouApp;
import qingzhou.api.annotations.App;
import qingzhou.api.annotations.I18n;

@App(icon = "/icons/kafka.png", roles = "admin",
        name = {"Kafka管理", "en:Kafka Manager"},
        info = {"Kafka 管理应用，提供 Broker 状态、主题与分区、请求指标、JVM 与系统监控等功能。",
                "en:Kafka management application with broker status, topics, partitions, request metrics, JVM and system monitoring."})

@I18n(name = {"基础信息", "en:Basic Info"}, code = "Basic")
@I18n(name = {"消息", "en:Message"}, code = "Message")
@I18n(name = {"流量", "en:Traffic"}, code = "Traffic")
@I18n(name = {"磁盘", "en:Disk"}, code = "Disk")
@I18n(name = {"响应耗时", "en:Latency"}, code = "Latency")
@I18n(name = {"错误", "en:Error"}, code = "Error")
@I18n(name = {"线程", "en:Thread"}, code = "Thread")
@I18n(name = {"内存", "en:Memory"}, code = "Memory")
@I18n(name = {"垃圾回收", "en:GC"}, code = "GC")
@I18n(name = {"进程", "en:Process"}, code = "Process")
@I18n(name = {"系统资源", "en:OS Resources"}, code = "Os")
@I18n(name = {"文件句柄", "en:File Descriptors"}, code = "File")
public class KafkaApp implements QingzhouApp {
    @Override
    public void start(AppContext appContext) {
        // attach 失败时统一转 response.error()，避免冒泡为 HTTP 500。
        // Dashboard 首页需渲染"未启动"状态，不走此拦截，由 Dashboard.show() 自行 try-catch。
        appContext.addActionFilter((request, chain) -> {
            String model = request.getModel();
            if ("dashboard".equals(model)) {
                chain.doFilter();
                return;
            }
            try {
                chain.doFilter();
            } catch (KafkaNotRunningException e) {
                request.getResponse()
                        .success(false)
                        .message("Kafka Broker 未启动或无法 attach，请先启动 Kafka 后重试")
                        .messageLevel(qingzhou.api.Response.MessageLevel.warn);
            }
        });
    }

    @Override
    public void stop() {
    }
}
