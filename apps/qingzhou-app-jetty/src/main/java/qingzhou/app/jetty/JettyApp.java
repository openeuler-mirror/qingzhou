package qingzhou.app.jetty;

import qingzhou.api.AppContext;
import qingzhou.api.QingzhouApp;
import qingzhou.api.annotations.App;
import qingzhou.api.annotations.I18n;

@App(code = "jetty", icon = "/logo.png",
        labels = "应用服务器",
        roles = "admin",
        name = {"Jetty管理", "en:Jetty Manager"},
        info = {"Jetty 运行监控应用，以外围方式采集通道、应用、JVM 与系统指标，不修改目标 Jetty。",
                "en:Jetty runtime monitoring with connector, application, JVM and system metrics, read-only."})

@I18n(name = {"基础信息", "en:Basic Info"}, code = "Basic")
@I18n(name = {"连接", "en:Connection"}, code = "Connection")
@I18n(name = {"内存", "en:Memory"}, code = "Memory")
@I18n(name = {"进程", "en:Process"}, code = "Process")
@I18n(name = {"系统资源", "en:OS Resources"}, code = "Os")
@I18n(name = {"文件句柄", "en:File Descriptors"}, code = "File")
@I18n(name = {"垃圾回收", "en:GC"}, code = "GC")
public class JettyApp implements QingzhouApp {
    @Override
    public void start(AppContext appContext) {
        // attach 失败时统一转 response.message()，避免冒泡为 HTTP 500。
        // Dashboard 首页需渲染"未启动"状态，不走此拦截，由 Dashboard.show() 自行处理。
        appContext.addActionFilter((request, chain) -> {
            if ("dashboard".equals(request.getModel())) {
                chain.doFilter();
                return;
            }
            try {
                chain.doFilter();
            } catch (JettyNotRunningException e) {
                request.getResponse()
                        .success(false)
                        .message("Jetty 未启动，请先启动 Jetty 后重试")
                        .messageLevel(qingzhou.api.Response.MessageLevel.warn);
            }
        });
    }

    @Override
    public void stop() {
    }
}
