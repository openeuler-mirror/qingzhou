package qingzhou.app.springboot;

import qingzhou.api.AppContext;
import qingzhou.api.QingzhouApp;
import qingzhou.api.Response;
import qingzhou.api.annotations.App;
import qingzhou.api.annotations.I18n;
import qingzhou.api.annotations.Menu;

/**
 * Spring Boot 监控应用：目标进程由引擎自动发现（jar 路径 + PID），应用按 PID attach 做只读诊断。
 * 不依赖目标启用 Actuator / JMX，也不修改目标应用的代码与配置。
 */
@App(code = "springboot", roles = "admin", icon = "/icons/springboot.png",
        name = {"Spring Boot 监控", "en:Spring Boot Monitor"},
        info = {"对自动发现的 Spring Boot 进程做只读诊断：JVM、线程、内存、GC、MBean 与转储。",
                "en:Read-only diagnostics for auto-discovered Spring Boot processes."})
@Menu(name = {"JVM", "en:JVM"}, code = "jvm", icon = "Cpu", order = 2)
@Menu(name = {"诊断", "en:Diagnostics"}, code = "diagnose", icon = "Tools", order = 4)
@I18n(name = {"基本信息", "en:Basic"}, code = "Basic")
@I18n(name = {"内存", "en:Memory"}, code = "Memory")
@I18n(name = {"垃圾回收", "en:GC"}, code = "Gc")
@I18n(name = {"线程", "en:Thread"}, code = "Thread")
@I18n(name = {"类加载", "en:Class Loading"}, code = "Class")
@I18n(name = {"操作系统", "en:OS"}, code = "Os")
@I18n(name = {"进程", "en:Process"}, code = "Process")
@I18n(name = {"产物", "en:Artifact"}, code = "Artifact")
@I18n(name = {"连接", "en:Connection"}, code = "Connection")
public class SpringBootApp implements QingzhouApp {
    @Override
    public void start(AppContext appContext) {
        // attach 失败统一转 response.message()，避免冒泡为 HTTP 500。
        // Dashboard 需渲染"未启动"状态，不走此拦截，由 Dashboard.show() 自行处理。
        appContext.addActionFilter((request, chain) -> {
            if ("dashboard".equals(request.getModel())) {
                chain.doFilter();
                return;
            }
            try {
                chain.doFilter();
            } catch (SpringBootNotRunningException e) {
                request.getResponse()
                        .success(false)
                        .message("Spring Boot 进程未运行或无法连接，请确认进程存活后重试")
                        .messageLevel(Response.MessageLevel.warn);
            }
        });
    }
}
