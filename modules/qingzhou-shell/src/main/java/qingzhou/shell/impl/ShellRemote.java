package qingzhou.shell.impl;

import java.nio.charset.StandardCharsets;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.crypto.EpochKeyRotatingCipher;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.http.client.*;
import qingzhou.registry.*;
import qingzhou.shell.ShellService;
import qingzhou.shell.impl.ShellCommand.Os;

/**
 * 远端实例的 shell 委派：定位实例、判定目标 OS，经加密通道调用 agent。
 * 信封加密 + AAD 绑定与防重放由实现完成，调用方不接触密文与密钥。
 */
@Component(service = ShellRemote.class)
public class ShellRemote {
    // 须大于 agent 侧最大命令超时（30s）：让 agent 先给出超时结果，而不是中心先断连
    private static final int TIMEOUT_MILLIS = 35_000;
    // 心跳中断的实例多半已不可达：连接阶段快速失败，不让请求长时间挂起
    private static final int OFFLINE_CONNECT_TIMEOUT_MILLIS = 5_000;

    @Reference
    private Registry registry;
    @Reference
    private AgentDomainService agentDomainService;
    @Reference
    private HttpClient httpClient;

    // 本机与远端都取原始 os 字符串，统一归一化为枚举
    Os os(String instanceId) {
        String os = Constants.LOCAL_INSTANCE_ID.equals(instanceId)
                ? System.getProperty("os.name", "")
                : remote(instanceId).instance.getOs();
        return Os.of(os);
    }

    String execute(String instanceId, String requestJson) throws Exception {
        Target target = remote(instanceId);
        InstanceInfo instance = target.instance;
        String protocol = instance.isSslEnabled() ? "https" : "http";
        String url = protocol + "://" + instance.getHost() + ":" + instance.getPort()
                + instance.getContextPath() + "/agent" + ShellService.REMOTE_SHELL_URI;

        EpochKeyRotatingCipher cipher = agentDomainService.getInstanceCipher(
                instance.getDomain(), instance.getInstanceSecret());
        byte[] aad = agentDomainService.aadForAgent(instance.getId(), ShellService.REMOTE_SHELL_URI);
        byte[] encrypted = cipher.encrypt(requestJson.getBytes(StandardCharsets.UTF_8), aad);
        Response response = httpClient.send(httpClient.buildRequest(url)
                .connectTimeout(target.offline ? OFFLINE_CONNECT_TIMEOUT_MILLIS : TIMEOUT_MILLIS)
                .readTimeout(TIMEOUT_MILLIS)
                .method(HttpMethod.POST)
                .body(encrypted));
        if (response.getStatus() != 200) {
            throw new IllegalStateException("remote shell failed [" + response.getStatus() + "]");
        }
        byte[] body = response.getBody();
        if (body == null || body.length == 0) {
            throw new IllegalStateException("empty shell response");
        }
        return new String(cipher.decrypt(body, agentDomainService.responseAad(aad)), StandardCharsets.UTF_8);
    }

    // 并发契约：健康检查可能随时移除实例
    private Target remote(String instanceId) {
        InstanceInfo instance = registry.getRemoteInstance(instanceId);
        if (instance != null) return new Target(instance, false);
        // 心跳中断的实例可能仍然存活：离线记录只读复用，执行失败由调用方容错
        for (InstanceInfo offline : registry.getOfflineInstances()) {
            if (instanceId.equals(offline.getId())) return new Target(offline, true);
        }
        throw new IllegalArgumentException("unknown instance");
    }

    private static final class Target {
        final InstanceInfo instance;
        final boolean offline;

        Target(InstanceInfo instance, boolean offline) {
            this.instance = instance;
            this.offline = offline;
        }
    }
}
