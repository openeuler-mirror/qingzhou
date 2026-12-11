package qingzhou.registry.impl;

import java.nio.charset.StandardCharsets;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.crypto.EpochKeyRotatingCipher;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.http.client.HttpClient;
import qingzhou.http.client.HttpMethod;
import qingzhou.http.client.Response;
import qingzhou.registry.AgentDomainService;
import qingzhou.registry.AgentShellService;
import qingzhou.registry.Constants;
import qingzhou.registry.Registry;

@Component(service = AgentShellService.class)
public class AgentShellServiceImpl implements AgentShellService {
    // 须大于 agent 侧最大命令超时（30s）：让 agent 先给出超时结果，而不是中心先断连
    private static final int TIMEOUT_MILLIS = 35_000;

    @Reference
    private Registry registry;
    @Reference
    private AgentDomainService agentDomainService;
    @Reference
    private HttpClient httpClient;

    @Override
    public String call(String instanceId, String requestJson) throws Exception {
        InstanceInfo instance = registry.getRemoteInstance(instanceId);
        if (instance == null) { // 并发契约：健康检查可能随时移除实例
            throw new IllegalArgumentException("unknown instance");
        }

        String protocol = instance.isSslEnabled() ? "https" : "http";
        String url = protocol + "://" + instance.getHost() + ":" + instance.getPort()
                + instance.getContextPath() + "/agent" + Constants.REMOTE_SHELL_URI;

        EpochKeyRotatingCipher cipher = agentDomainService.getInstanceCipher(
                instance.getDomain(), instance.getInstanceSecret());
        byte[] aad = agentDomainService.aadForAgent(instance.getId(), Constants.REMOTE_SHELL_URI);
        byte[] encrypted = cipher.encrypt(requestJson.getBytes(StandardCharsets.UTF_8), aad);
        Response response = httpClient.send(httpClient.buildRequest(url)
                .trustAllCertificates() // 受控内网降级：跳过注册中心自签证书校验，需 allow_ssl_trust_all=true
                .connectTimeout(TIMEOUT_MILLIS)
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
}