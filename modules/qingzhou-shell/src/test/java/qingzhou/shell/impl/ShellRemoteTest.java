package qingzhou.shell.impl;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.crypto.EpochKeyRotatingCipher;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.http.client.HttpClient;
import qingzhou.http.client.Request;
import qingzhou.http.client.Response;
import qingzhou.registry.AgentDomainService;
import qingzhou.registry.Registry;
import qingzhou.shell.ShellService;
import qingzhou.shell.impl.ShellCommand.Os;

/**
 * 心跳中断的实例仍可作为终端目标：在线表未命中时只读回退到离线记录，离线目标连接阶段 5 秒快速失败、
 * 读超时不变；两张表都没有的实例才拒绝。
 */
public class ShellRemoteTest {

    private static final String RESPONSE = "{\"output\":\"ok\"}";

    /** 最后一次发出的请求：地址与两个超时 */
    private static final class Sent {
        String url;
        int connectTimeout;
        int readTimeout;
    }

    @Test
    public void onlineInstanceUsesItsOwnRecordAndDefaultTimeouts() throws Exception {
        Sent sent = new Sent();
        ShellRemote shellRemote = shellRemote(instance("inst-a", "10.0.0.1", "Windows Server 2019"),
                Collections.emptyList(), sent);

        Assert.assertEquals(shellRemote.os("inst-a"), Os.WINDOWS);
        Assert.assertEquals(shellRemote.execute("inst-a", "{}"), RESPONSE);
        Assert.assertEquals(sent.url, "http://10.0.0.1:7900/agent" + ShellService.REMOTE_SHELL_URI);
        Assert.assertEquals(sent.connectTimeout, 35_000);
        Assert.assertEquals(sent.readTimeout, 35_000);
    }

    @Test
    public void offlineInstanceFallsBackToOfflineRecordWithShortConnectTimeout() throws Exception {
        Sent sent = new Sent();
        ShellRemote shellRemote = shellRemote(null,
                Collections.singletonList(instance("inst-b", "10.0.0.2", "Linux 5.15 amd64")), sent);

        Assert.assertEquals(shellRemote.os("inst-b"), Os.LINUX);
        Assert.assertEquals(shellRemote.execute("inst-b", "{}"), RESPONSE);
        Assert.assertEquals(sent.url, "http://10.0.0.2:7900/agent" + ShellService.REMOTE_SHELL_URI);
        Assert.assertEquals(sent.connectTimeout, 5_000);
        Assert.assertEquals(sent.readTimeout, 35_000);
    }

    @Test
    public void onlineRecordWinsWhenBothTablesHaveTheInstance() throws Exception {
        Sent sent = new Sent();
        ShellRemote shellRemote = shellRemote(instance("inst-c", "10.0.0.3", "Windows 10"),
                Collections.singletonList(instance("inst-c", "10.0.0.4", "Linux")), sent);

        Assert.assertEquals(shellRemote.os("inst-c"), Os.WINDOWS);
        Assert.assertEquals(shellRemote.execute("inst-c", "{}"), RESPONSE);
        Assert.assertEquals(sent.url, "http://10.0.0.3:7900/agent" + ShellService.REMOTE_SHELL_URI);
    }

    @Test
    public void unknownInstanceIsRejected() throws Exception {
        ShellRemote shellRemote = shellRemote(null,
                Collections.singletonList(instance("inst-b", "10.0.0.2", "Linux")), new Sent());

        try {
            shellRemote.os("inst-x");
            Assert.fail("unknown instance should be rejected");
        } catch (IllegalArgumentException e) {
            Assert.assertEquals(e.getMessage(), "unknown instance");
        }
    }

    private static InstanceInfo instance(String id, String host, String os) {
        InstanceInfo info = new InstanceInfo();
        info.setId(id);
        info.setHost(host);
        info.setPort(7900);
        info.setOs(os);
        return info;
    }

    private static ShellRemote shellRemote(InstanceInfo online, List<InstanceInfo> offline, Sent sent)
            throws Exception {
        Registry registry = proxy(Registry.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getRemoteInstance":
                    return online != null && online.getId().equals(args[0]) ? online : null;
                case "getOfflineInstances":
                    return offline;
                default:
                    return null;
            }
        });
        // 密码器原样返回入参：这里只验证目标定位与超时，加解密另有各自的测试
        EpochKeyRotatingCipher cipher = proxy(EpochKeyRotatingCipher.class, (proxy, method, args) -> args[0]);
        AgentDomainService agentDomainService = proxy(AgentDomainService.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getInstanceCipher":
                    return cipher;
                case "aadForAgent":
                case "responseAad":
                    return new byte[0];
                default:
                    return null;
            }
        });
        Request request = proxy(Request.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "connectTimeout":
                    sent.connectTimeout = (Integer) args[0];
                    return proxy;
                case "readTimeout":
                    sent.readTimeout = (Integer) args[0];
                    return proxy;
                case "method":
                case "body":
                    return proxy;
                default:
                    return null;
            }
        });
        Response response = proxy(Response.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getStatus":
                    return 200;
                case "getBody":
                    return RESPONSE.getBytes(StandardCharsets.UTF_8);
                default:
                    return null;
            }
        });
        HttpClient httpClient = proxy(HttpClient.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "buildRequest":
                    sent.url = (String) args[0];
                    return request;
                case "send":
                    return response;
                default:
                    return null;
            }
        });

        ShellRemote shellRemote = new ShellRemote();
        inject(shellRemote, "registry", registry);
        inject(shellRemote, "agentDomainService", agentDomainService);
        inject(shellRemote, "httpClient", httpClient);
        return shellRemote;
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = ShellRemote.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private interface Handler {
        Object invoke(Object proxy, Method method, Object[] args) throws Throwable;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, Handler handler) {
        return (T) Proxy.newProxyInstance(ShellRemoteTest.class.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> handler.invoke(proxy, method, args));
    }
}
