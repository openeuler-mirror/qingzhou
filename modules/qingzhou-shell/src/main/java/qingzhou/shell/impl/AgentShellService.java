package qingzhou.shell.impl;

/**
 * 中心→远端实例 WebShell 通道（bundle 内私有契约，不对外 export）：
 * 请求/响应均为信封内明文 JSON，
 * 加密、AAD 绑定与防重放由实现完成，调用方不接触密文与密钥。
 */
public interface AgentShellService {
    String call(String instanceId, String requestJson) throws Exception;
}