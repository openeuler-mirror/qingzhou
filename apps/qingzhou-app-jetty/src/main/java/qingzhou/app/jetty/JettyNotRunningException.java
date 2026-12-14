package qingzhou.app.jetty;

/**
 * attach 失败时抛出：目标安装路径下没有运行中、jetty.home 匹配的 Jetty 进程。
 * 继承 Error 而非 RuntimeException：JettyProcess.read() 的 catch(Exception) 重试会穿透它，
 * 模型层的 catch(Exception) 包装也会穿透它，最终被 JettyApp 注册的 ActionFilter 捕获转 response.message()。
 */
class JettyNotRunningException extends Error {
    JettyNotRunningException(String jettyHome) {
        super("未找到与安装路径匹配的运行中 Jetty: " + jettyHome);
    }
}
