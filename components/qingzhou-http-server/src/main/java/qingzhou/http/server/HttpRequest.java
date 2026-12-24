package qingzhou.http.server;

import java.util.List;
import java.util.Map;

public interface HttpRequest {
    /**
     * 请求来源地址。开启 trust_proxy 且请求带 X-Forwarded-For 时，从右往左跳过 trusted_proxy_hops 个
     * 可信代理段取真实客户端（默认 1 跳），否则取直连地址。锁定、限流、审计与在线会话统一以此作为来源口径。
     */
    String getRemoteHost();

    String getPath();

    /**
     * 原始未解码的请求 URI（含 query）。
     * 仅可用于日志与展示：<b>禁止</b>用于路由或任何安全判断——它未做解码与规范化。
     */
    String getRawUri();

    /**
     * 取同名参数的第一个值。同名参数按「query 在前、表单体在后」合并，同名时返回 query 中的值；
     * 需要区分来源时应自行拆分处理。
     * 表单体参数仅聚合请求可用；流式（multipart）请求须在 StreamHandler 中自行解析。
     */
    String getParameter(String name);

    /**
     * 全部参数（query 与表单体合并后的只读视图）。同名参数按「query 在前、表单体在后」排列。
     * 流式（multipart）请求不含表单体部分。
     */
    Map<String, List<String>> getParameters();

    String getHeader(String name);

    String getCookie(String name);

    String getContentType();

    String getMethod();

    /**
     * 本次连接的协议标识（http/https），由框架按实际连接给出。
     * 安全相关判定（Cookie 的 Secure、HSTS 等）须以此为准，不能依据配置字符串。
     */
    String getScheme();

    boolean isFormUrlencoded();

    /**
     * 请求体。返回内部数组，<b>调用方不得修改</b>其内容——参数解析缓存基于同一数组。
     * 流式（multipart）请求体不进内存，恒返回 null。
     */
    byte[] getBody();

    // 认证主体：由认证层写入，handler 只读；未认证时为 null
    String getPrincipal();

    // 认证角色：返回副本，handler 只读；未认证时为 null
    String[] getRoles();

    /**
     * 本次请求的追踪编号，每个请求一个。该请求产生的审计记录都带上它，便于把相关记录关联起来。
     */
    String getTraceId();
}
