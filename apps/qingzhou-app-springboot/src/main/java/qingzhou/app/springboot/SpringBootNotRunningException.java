package qingzhou.app.springboot;

/**
 * 目标 Spring Boot 进程未运行、PID 已失效，或 PID 被系统复用后与探测到的 jar 不匹配。
 * 继承 Error：SpringBootProcess.read() 的 catch(Exception) 重试与模型层 catch(Exception) 包装都会穿透它，
 * 最终由 SpringBootApp 注册的 ActionFilter 转成 response.message()。
 */
class SpringBootNotRunningException extends Error {
    SpringBootNotRunningException(String jarPath) {
        super("未找到与 " + jarPath + " 匹配的运行中 Spring Boot 进程");
    }

    SpringBootNotRunningException(String jarPath, Throwable cause) {
        super("无法连接 " + jarPath + " 对应的 Spring Boot 进程", cause);
    }
}
