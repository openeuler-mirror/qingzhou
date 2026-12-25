package qingzhou.http.server.impl;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import io.netty.channel.ChannelOption;
import io.netty.handler.ssl.SslContext;
import org.osgi.service.component.annotations.*;
import qingzhou.common.Configs;
import qingzhou.common.IpUtil;
import qingzhou.crypto.Crypto;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpServer;
import qingzhou.logger.Logger;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.resources.LoopResources;

@Component(immediate = true, configurationPid = "qingzhou-http-server", configurationPolicy = ConfigurationPolicy.REQUIRE,
        service = {HttpServer.class, HttpServerImpl.class}) // 指标抓取须按实现类取连接数，接口未暴露该只读量
public class HttpServerImpl implements HttpServer {
    @Reference
    private Crypto crypto;
    @Reference
    private Logger logger;
    @Reference
    private HandlerManager handlerManager;
    @Reference
    private DispatcherHandler dispatcherHandler;

    // advertised_host 未配置时的自报回连地址：绑定地址解析后排除通配/回环/不可解析，激活期判定一次
    private String host;
    private String fallbackHost;
    private boolean sslEnabled;
    private LoopResources loopResources;
    private DisposableServer disposableServer;
    // 连接数上限内计数：关闭回调是唯一归还点，故实例级持有即可，无需随配置重建
    private final AtomicInteger connections = new AtomicInteger();

    int activeConnections() {
        return connections.get();
    }

    @Activate
    public void start(Map<String, String> config) throws Exception {
        Configs configs = new Configs(config);
        // 纯配置校验须先于任何资源创建：激活失败时 @Deactivate 不会被调用，晚校验会泄漏已创建的 EventLoop
        int selectorThreads = configs.atLeast("selector", 1, 1);
        int workerThreads = configs.atLeast("worker", 1, Runtime.getRuntime().availableProcessors() * 2L);
        // 默认 60 秒：SSE 等长连接在两个数据包之间可能长时间静默，过低会切断正常业务；0 表示不启用空闲超时
        int idleTimeout = configs.atLeast("idle_timeout", 0, 60);
        host = configs.getOrDefault("host", "127.0.0.1");
        int port = configs.port("port");
        int maxKeepAliveRequests = configs.atLeast("max_keep_alive_requests", 1, 100);
        int maxConnections = configs.atLeast("max_connections", 0, 10_000);
        sslEnabled = configs.getOrDefault("ssl_enabled", true);
        boolean allowPlaintext = configs.getOrDefault("allow_plaintext", false);
        if (!sslEnabled && !IpUtil.isLoopback(host) && !allowPlaintext) {
            // 非环回地址上的明文会让口令与令牌暴露在链路上；经 TLS 反代暴露时用 allow_plaintext 显式确认
            throw new IllegalStateException("ssl_enabled must be true when host is not loopback: " + host
                    + " (or set qingzhou-http-server.allow_plaintext=true when served only via a trusted TLS proxy)");
        }

        // 创建可复用的 EventLoop 资源（生产必备：避免线程池重复创建，支持优雅关闭）
        loopResources = LoopResources.create(
                "http-server",  // 线程名称前缀（方便排查）
                selectorThreads,      // Boss线程数
                workerThreads,        // Worker线程数
                true                  // 是否为守护线程（生产建议true，不阻塞应用退出）
        );
        // 构建生产级 HTTP 服务（配置超时、线程池、TCP 选项）
        reactor.netty.http.server.HttpServer httpServer = reactor.netty.http.server.HttpServer.create()
                .host(host)
                .port(port)
                .runOn(loopResources)
                // TCP 底层配置：限制连接队列并启用存活探测
                .option(ChannelOption.SO_REUSEADDR, true) // tcp 层端口复用（高效，但有数据混乱低风险，因netty等框架有容错检测故可打开）
                .option(ChannelOption.SO_BACKLOG, 1024) // tcp 层连接队列，应对突发流量避免客户端被拒绝，过大会消耗系统资源
                .childOption(ChannelOption.SO_KEEPALIVE, true) // tcp 层保活探测，避免对方意外断电等资源无效占用
                .childOption(ChannelOption.TCP_NODELAY, true) // 现代带宽充足，路由器处理能力强，「小包风暴」的影响远小于实时性不足带来的业务问题
                .httpRequestDecoder(spec -> spec.maxInitialLineLength(4096).maxHeaderSize(8192)) // 显式收敛请求行/头，不依赖框架默认值（升级即行为漂移）
                .handle(dispatcherHandler); // 业务路由

        // 一条连接无任何读写活动则关闭释放资源；0 表示不启用，留给 SSE 等长连接
        if (idleTimeout > 0) {
            httpServer = httpServer.idleTimeout(Duration.ofSeconds(idleTimeout));
        }

        // 单连接保活请求数上限：防止慢连接长期占用同一连接的请求配额
        httpServer = httpServer.maxKeepAliveRequests(maxKeepAliveRequests);

        // 连接总数上限（0 表示不限）：限制实际 TCP 连接数，防慢连接洪水占满连接槽。
        // 业内常见做法：在连接建立处计数，超限即关闭新连接；计数以连接关闭为唯一归还点，避免计数漂移。
        if (maxConnections > 0) {
            httpServer = httpServer.doOnConnection(connection -> {
                // 先注册归还回调：被拒连接同样要走这条路，否则计数只增不减，最终永久拒绝所有连接
                connection.channel().closeFuture().addListener(future -> connections.decrementAndGet());
                if (connections.incrementAndGet() > maxConnections) {
                    HttpMetrics.connectionRejected();
                    connection.channel().close(); // 超限：立即关闭，不占用 EventLoop 与请求配额
                }
            });
        }

        try {
            if (sslEnabled) {
                SslContext sslContext = SslContextBuilder.buildSslContext(config, crypto, logger);
                httpServer = httpServer.secure(spec -> spec.sslContext(sslContext));
            }
            disposableServer = httpServer.bindNow();
        } catch (Exception e) {
            disposeOnStartFailure(e); // 激活失败时 @Deactivate 不会被调用，已创建的 EventLoop 须在此回收
            throw e;
        }

        // 用实际端口：port=0 时由操作系统分配，配置里的 0 无法用于排障
        if (!sslEnabled) logger.warn("http server is using plaintext HTTP; enable TLS before remote exposure");
        // 管控台挂在全局前缀下，url 须含 context_path，否则配置非默认前缀时打印的访问地址打不开
        logger.info("http server started: " + (sslEnabled ? "https" : "http") + "://" + host + ":" + disposableServer.port()
                + dispatcherHandler.getContextPath() + "/web");
    }

    @Deactivate
    public void stop() {
        disposeResources();
        logger.info("http server stopped");
    }


    @Override
    public String getFallbackHost() {
        if (fallbackHost == null) {
            try {
                // 按解析后的地址属性判定而非字符串枚举："0"、hosts 别名等通配/回环变体枚举覆盖不全（实测 "0" 解析为通配）。
                // 通配不可路由、回环会诱导中心回连自身、解析失败中心同样无法回连——均不上报，由中心按连接源推断
                InetAddress address = InetAddress.getByName(host);
                fallbackHost = address.isAnyLocalAddress() || address.isLoopbackAddress() ? "" : host;
            } catch (UnknownHostException e) {
                fallbackHost = ""; // 外部配置不合法按无结果处理：此种绑定本身也无法监听，仅保证不上报不可达地址
            }
        }
        return fallbackHost;
    }

    @Override
    public int getPort() {
        if (disposableServer == null) throw new IllegalStateException("http server is not started");
        return disposableServer.port();
    }

    @Override
    public boolean isSslEnabled() {
        return sslEnabled;
    }

    @Override
    public String getContextPath() {
        return dispatcherHandler.getContextPath();
    }

    // 释放失败不得掩盖真正的启动失败原因，否则排障看到的是释放异常而非端口/密钥库问题
    private void disposeOnStartFailure(Exception startError) {
        try {
            disposeResources();
        } catch (Exception releaseError) {
            startError.addSuppressed(releaseError);
        }
    }

    // 两类资源独立收尾：服务端关闭失败也必须继续回收 EventLoop
    private void disposeResources() {
        try {
            if (disposableServer != null) {
                try {
                    // 在途请求宽限 5s 即可：SSE 等长连接不会自行收尾，长等只会拖慢退出；
                    // 超时 disposeNow 会抛异常，捕获记日志，不中断后续组件停止
                    disposableServer.disposeNow(Duration.ofSeconds(5));
                } catch (Exception e) {
                    logger.warn("http server dispose did not finish in 5s, in-flight requests are cut off: " + e.getMessage());
                }
            }
        } finally {
            disposableServer = null;
            if (loopResources != null) {
                try {
                    // 显式缩短静默期（默认 2s）与超时（默认 15s）：此时监听端口与存量连接已关闭，
                    // 剩余仅收尾任务，长静默期只会拖慢退出；即便超时，守护线程也不阻塞 JVM 退出
                    loopResources.disposeLater(Duration.ofMillis(200), Duration.ofSeconds(2))
                            .timeout(Duration.ofSeconds(3))
                            .onErrorResume(ex -> {
                                logger.error("failed to close loop resources:", ex);
                                return Mono.empty();
                            })
                            .block(Duration.ofSeconds(5));
                } finally {
                    loopResources = null;
                }
            }
        }
    }

    @Override
    public void registerHttpHandler(HttpHandler httpHandler, String handlePath) {
        registerHttpHandler(httpHandler, handlePath, false, false);
    }

    @Override
    public void registerHttpHandler(HttpHandler httpHandler, String handlePath, boolean noAuth, String... methods) {
        registerHttpHandler(httpHandler, handlePath, noAuth, false, methods);
    }

    @Override
    public void registerHttpHandler(HttpHandler httpHandler, String handlePath,
                                    boolean noAuth, boolean allowOpaqueOrigin, String... methods) {
        Map<String, String> properties = new HashMap<>();
        properties.put(HttpHandler.HANDLE_PATH, handlePath);
        properties.put(HttpHandler.HANDLE_PATH_ABSOLUTE, "true");
        if (noAuth) {
            properties.put(HttpHandler.HANDLE_NO_AUTH, "true");
        }
        if (allowOpaqueOrigin) {
            properties.put(HttpHandler.HANDLE_ALLOW_OPAQUE_ORIGIN, "true");
        }
        if (methods != null && methods.length > 0) {
            properties.put(HttpHandler.HANDLE_METHODS, String.join(",", methods));
        }
        handlerManager.addHttpHandler(httpHandler, properties, null);
    }

    @Override
    public void unregisterHttpHandler(HttpHandler httpHandler) {
        handlerManager.removeHttpHandler(httpHandler);
    }
}
