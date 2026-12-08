package qingzhou.app.rocketmq;

import qingzhou.api.AppContext;
import qingzhou.api.QingzhouApp;
import qingzhou.api.annotations.App;
import qingzhou.api.annotations.I18n;

@App(icon = "/icons/rocketmq.png", roles = "admin",
        name = {"RocketMQ管理", "en:RocketMQ Manager"},
        info = {"RocketMQ 管理应用，提供 Broker 状态、主题与队列、消费进度、JVM 与系统监控等功能。",
                "en:RocketMQ management application with broker status, topics and queues, consumer progress, JVM and system monitoring."})

@I18n(name = {"基础信息", "en:Basic Info"}, code = "Basic")
@I18n(name = {"集群", "en:Cluster"}, code = "Cluster")
@I18n(name = {"消息", "en:Message"}, code = "Message")
@I18n(name = {"流量", "en:Traffic"}, code = "Traffic")
@I18n(name = {"存储", "en:Storage"}, code = "Storage")
@I18n(name = {"线程", "en:Thread"}, code = "Thread")
@I18n(name = {"内存", "en:Memory"}, code = "Memory")
@I18n(name = {"垃圾回收", "en:GC"}, code = "GC")
@I18n(name = {"进程", "en:Process"}, code = "Process")
@I18n(name = {"系统资源", "en:OS Resources"}, code = "Os")
@I18n(name = {"文件句柄", "en:File Descriptors"}, code = "File")
public class RocketMqApp implements QingzhouApp {
    @Override
    public void start(AppContext appContext) {
        // 首页自行渲染"未启动"状态；其余模型的不可用异常统一转为页面提示，避免冒泡成 HTTP 500。
        appContext.addActionFilter((request, chain) -> {
            if ("dashboard".equals(request.getModel())) {
                chain.doFilter();
                return;
            }
            try {
                chain.doFilter();
            } catch (RocketMqNotRunningException e) {
                request.getResponse()
                        .success(false)
                        .message("RocketMQ Broker 未启动或无法访问，请先启动 NameServer/Broker 后重试")
                        .messageLevel(qingzhou.api.Response.MessageLevel.warn);
            }
        });
    }

    @Override
    public void stop() {
    }
}
