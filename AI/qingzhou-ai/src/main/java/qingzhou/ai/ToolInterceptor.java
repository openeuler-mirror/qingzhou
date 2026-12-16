package qingzhou.ai;

import java.util.Map;

public interface ToolInterceptor {
    String intercept(String toolName, Map<String, Object> argsMap, InterceptorContext context);

    interface InterceptorContext {
        // 认证主体
        default String getPrincipal() {
            return null;
        }

        // 认证角色
        default String[] getRoles() {
            return null;
        }

        // 发起本次调用的客户端地址，用于审计
        default String getClientIp() {
            return "";
        }

        // 发起本次调用的客户端，用于审计
        default String getUserAgent() {
            return "";
        }

        // 发起本次调用的请求的追踪编号
        default String getTraceId() {
            return "";
        }
    }
}
