package qingzhou.agent;

import java.io.UnsupportedEncodingException;
import java.net.ConnectException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import org.osgi.service.component.annotations.*;
import qingzhou.common.Configs;
import qingzhou.crypto.EpochKeyRotatingCipher;
import qingzhou.dto.meta.InstanceInfo;
import qingzhou.http.client.*;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.monitor.api.Metric;
import qingzhou.monitor.api.MetricProvider;
import qingzhou.registry.AgentDomainService;
import qingzhou.registry.Constants;

@Component(configurationPid = "qingzhou-agent", configurationPolicy = ConfigurationPolicy.REQUIRE,
        property = MetricProvider.PROVIDER_ID + "=" + AgentMetrics.METRIC_PROVIDER_ID)
public class Heartbeat implements MetricProvider {
    // 心跳周期默认 6s：单次请求上限 2s，配合固定速率保证中心侧健康检查的存活窗口不被拖慢
    private static final int REQUEST_TIMEOUT_MILLIS = 2000;

    @Reference
    private HttpClient httpClient;
    @Reference
    private Logger logger;
    @Reference
    private Json json;
    @Reference
    private AgentInstanceManager agentInstanceManager;
    @Reference
    private AgentCipherManager agentCipherManager;
    @Reference
    private AgentDomainService agentDomainService;

    // 配置顺序即发送顺序；每轮心跳向全部中心发送，任一中心失败不影响其余中心
    private List<String> registerUrls; // 保留配置原值，用于日志呈现用户实际填写的地址

    private Timer timer;
    // 是否至少一个中心已登记（该中心返回过 200/304）；由监控抓取线程读取，须 volatile
    private volatile boolean registered;

    // 心跳结果与失败原因分列：区分"中心拒绝"与"网络不可达"是定位注册问题的关键
    private final AtomicLong renewed = new AtomicLong();
    private final AtomicLong registeredCount = new AtomicLong();
    private final AtomicLong errorResponses = new AtomicLong();
    private final AtomicLong connectFailures = new AtomicLong();
    private final AtomicLong networkFailures = new AtomicLong();

    @Activate
    public void start(Map<String, String> config) {
        Configs configs = new Configs(config);
        List<String> urls = configs.splitList("url");
        if (urls.isEmpty()) { // 配置是外部输入边界：至少一个中心，缺少即激活失败
            throw new IllegalArgumentException("url must be configured");
        }
        registerUrls = urls;

        // 固定速率：单轮内多个中心依次超时也不得推迟下一周期，否则中心侧健康检查会因心跳漂移误判失联
        timer = new Timer("agent-heartbeat");
        timer.scheduleAtFixedRate(new TimerTask() {
            @Override
            public void run() {
                try {
                    if (agentInstanceManager.instanceChanged()) {
                        AgentMetrics.reregistration();
                        agentInstanceManager.reCacheInstanceInfo(); // 实例 id 稳定，仅 secret 与元数据轮换
                        registered = false; // 需要重新完整注册
                    }

                    send(); // 心跳即注册：注册报文同时承担存活保活（registry 健康检查依据 lastRefreshTime）。
                } catch (Exception e) {
                    logger.error("heartbeat service error", e);
                }
            }
        }, 0L, 1000L * configs.atLeast("heartbeat_interval_seconds", 2, 6));
    }

    @Deactivate
    public void stop() {
        if (timer != null) {
            timer.cancel();
        }
    }

    /**
     * 注册状态与中心数是实例是否被中心纳管的一手信号：registered 为 0 表示没有任何中心已登记，
     * 中心数与失败计数配合可定位通道中断。
     */
    @Override
    public Set<Metric> collectMetrics() {
        Set<Metric> metrics = new HashSet<>();
        metrics.add(Metric.of("registered", registered ? 1 : 0, Metric.Type.GAUGE));
        metrics.add(Metric.of("centers", registerUrls == null ? 0 : registerUrls.size(), Metric.Type.GAUGE));
        metrics.add(Metric.of("heartbeat_total", renewed.get(), Metric.Type.COUNTER,
                Collections.singletonMap("result", "renew")));
        metrics.add(Metric.of("heartbeat_total", registeredCount.get(), Metric.Type.COUNTER,
                Collections.singletonMap("result", "registered")));
        metrics.add(Metric.of("heartbeat_total", errorResponses.get(), Metric.Type.COUNTER,
                Collections.singletonMap("result", "error")));
        metrics.add(Metric.of("heartbeat_failures_total", connectFailures.get(), Metric.Type.COUNTER,
                Collections.singletonMap("reason", "connect")));
        metrics.add(Metric.of("heartbeat_failures_total", networkFailures.get(), Metric.Type.COUNTER,
                Collections.singletonMap("reason", "exception")));
        return metrics;
    }

    // 每轮向全部中心发送：任一中心失败只留警告并继续其余中心，不因单个中心故障放弃整轮。
    // 续期被拒说明该中心已丢失本实例（重启或超时剔除），立即改发完整注册补登，不必等下一轮；
    // 网络失败保留 registered：网络不可达不等于中心丢注册，避免无谓地重走完整注册。
    private void send() {
        boolean canRenew = registered;
        boolean succeeded = false;
        boolean rejected = false;
        for (String url : registerUrls) {
            SendResult result = sendTo(url, canRenew);
            if (result == SendResult.REJECTED && canRenew) {
                result = sendTo(url, false); // 补发完整注册
            }
            if (result == SendResult.REGISTERED) {
                succeeded = true;
            } else if (result == SendResult.REJECTED) {
                rejected = true;
            }
        }
        if (succeeded) {
            registered = true;
        } else if (rejected) {
            registered = false;
        }
    }

    private SendResult sendTo(String configuredUrl, boolean canRenew) {
        try {
            Payload payload = getPayload(canRenew);
            String requestUrl = registryUrl(configuredUrl) + "?"
                    + Constants.REMOTE_PARAMETER_DOMAIN_ID + "=" + encode(agentCipherManager.getAgentDomain())
                    + (payload.parameter.isEmpty() ? "" : "&" + payload.parameter);
            byte[] encrypted = payload.cipher.encrypt(payload.data.getBytes(StandardCharsets.UTF_8), payload.aad);
            Request request = httpClient.buildRequest(requestUrl)
                    .connectTimeout(REQUEST_TIMEOUT_MILLIS)
                    .readTimeout(REQUEST_TIMEOUT_MILLIS)
                    .method(HttpMethod.POST)
                    .body(encrypted);
            Response response = httpClient.send(request);

            if (response.getStatus() == 304) {
                renewed.incrementAndGet();
                return SendResult.REGISTERED;
            }

            // 200 只对应完整注册（续期成功恒为 304）；实例 id 由本端生成，无需从响应解析
            if (response.getStatus() != 200) {
                errorResponses.incrementAndGet();
                logger.warn("response code error [ " + response.getStatus() + " ] : " + configuredUrl);
                return SendResult.REJECTED;
            }

            registeredCount.incrementAndGet();
            logger.info(agentInstanceManager.getCachedInstance().getAppMetas().size() + " apps registered, server: " + configuredUrl);
            return SendResult.REGISTERED;
        } catch (ConnectException e) {
            connectFailures.incrementAndGet();
            logger.warn("failed to connect to the URL: " + configuredUrl + ", msg: " + e.getMessage());
            return SendResult.UNREACHABLE;
        } catch (Exception e) {
            networkFailures.incrementAndGet();
            logger.warn(e.getMessage(), e);
            return SendResult.UNREACHABLE;
        }
    }

    // 注册结果三态：网络不可达不等于实例失效，二者对 registered 的影响不同
    private enum SendResult {
        REGISTERED,
        REJECTED,
        UNREACHABLE
    }

    private String encode(String value) throws UnsupportedEncodingException {
        return URLEncoder.encode(value, "UTF-8"); // Java 8 无 Charset 重载
    }

    // 注册接口由配置的中心地址拼接而来：拼接只在此处发生，日志与告警一律呈现配置原值
    private String registryUrl(String configuredUrl) {
        String baseUrl = configuredUrl;
        while (baseUrl.endsWith("/")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        }
        return baseUrl + "/registry" + Constants.REMOTE_REGISTER_URI;
    }

    // canRenew 为 true 时续期：报文只带实例 id、进程与 JVM 信息、实例目录，用每实例密钥加密（缩小 instanceSecret 暴露窗口并防冒名续期）；
    // 为 false 时完整注册：发送全量实例信息（含 instanceId 与 instanceSecret），用域密钥加密
    private Payload getPayload(boolean canRenew) throws Exception {
        InstanceInfo cachedInstance = agentInstanceManager.getCachedInstance();
        if (canRenew) {
            // 进程、JVM 与实例目录在运行期不变，续期时顺带上报，中心据此补齐首次注册时还没有的字段
            Map<String, Object> renew = new LinkedHashMap<>();
            renew.put("id", cachedInstance.getId());
            renew.put("pid", cachedInstance.getPid());
            renew.put("jvmVendor", cachedInstance.getJvmVendor());
            renew.put("jvmVersion", cachedInstance.getJvmVersion());
            renew.put("javaHome", cachedInstance.getJavaHome());
            renew.put("home", cachedInstance.getHome());
            return new Payload(agentCipherManager.getInstanceCipher(),
                    json.toJson(renew),
                    agentDomainService.aadForRegistry(agentCipherManager.getAgentDomain(), cachedInstance.getId()),
                    Constants.REMOTE_PARAMETER_INSTANCE_ID + "=" + encode(cachedInstance.getId()));
        }
        // 元数据树按 DTO 初值精简后发送：缺省字段由中心反序列化补齐，规模与 annotation.json 同量级
        return new Payload(agentCipherManager.getAgentCipher(),
                json.toJsonNonDefault(cachedInstance),
                agentDomainService.aadForRegistry(agentCipherManager.getAgentDomain(), null),
                "");
    }

    private static class Payload {
        final EpochKeyRotatingCipher cipher;
        final String data;
        final byte[] aad;
        final String parameter;

        Payload(EpochKeyRotatingCipher cipher, String data, byte[] aad, String parameter) {
            this.cipher = cipher;
            this.data = data;
            this.aad = aad;
            this.parameter = parameter;
        }
    }
}
