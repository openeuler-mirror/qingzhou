package qingzhou.ai;

import java.util.Map;

public interface ToolCallInterceptionService {
    /**
     * @param clientIp 发起本次调用的客户端地址，用于审计
     * @param traceId  发起本次调用的请求的追踪编号，该请求产生的审计记录共用
     */
    String intercept(String toolName, Map<String, Object> args,
                     String principal, String[] roles,
                     String clientIp, String userAgent, String traceId);
}
