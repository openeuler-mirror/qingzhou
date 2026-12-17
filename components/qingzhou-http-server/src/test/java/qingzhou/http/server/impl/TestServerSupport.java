package qingzhou.http.server.impl;

import java.io.ByteArrayOutputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.logger.impl.LoggerImpl;

/**
 * http-server 测试公共夹具：端口 0 启动 + 实际端口读取 + 缓冲回显的流式 handler。
 */
final class TestServerSupport {
    private TestServerSupport() {
    }

    static TestServer startServer() throws Exception {
        return startServer(Collections.emptyMap());
    }

    // 在默认配置（端口 0、关闭 TLS）之上叠加用例自定义配置（如 cors_allowed_origins）
    static TestServer startServer(Map<String, String> extraConfig) throws Exception {
        Map<String, String> config = new HashMap<>();
        config.put("port", "0");
        config.put("ssl_enabled", "false");
        // 关闭全局路径前缀：存量用例按无前缀路径请求，前缀行为由专属用例覆盖
        config.put("context_path", "/");
        config.putAll(extraConfig);
        HttpServerImpl httpServer = HttpServerImplTest.start(config);
        try {
            return new TestServer(httpServer, httpServer.getPort());
        } catch (Exception e) {
            httpServer.stop(); // 端口读取失败时也不能泄漏已启动的服务
            throw e;
        }
    }

    // 与 crypto.init 同模式补齐激活：日志调用依赖 init 初始化的 throttle/tinylog，缺激活则首次日志即 NPE
    static LoggerImpl newLogger() {
        LoggerImpl logger = new LoggerImpl();
        Map<String, Object> loggerConfig = new HashMap<>();
        loggerConfig.put("loggers", "default");
        logger.init(loggerConfig);
        return logger;
    }

    // 缓冲全部上传字节并在完成后原样回写，供断言比对 multipart 内容
    static HttpHandler bufferingEchoHandler(AtomicReference<byte[]> received) {
        return new HttpHandler() {
            @Override
            public void handle(HttpRequest httpRequest, HttpResponse httpResponse) {
                httpResponse.status(400).finish(); // multipart 请求不会进入此方法
            }

            @Override
            public StreamHandler multipartStreamHandler() {
                return new StreamHandler() {
                    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                    private HttpResponse httpResponse;

                    @Override
                    public void onBegin(HttpRequest request, HttpResponse response) {
                        this.httpResponse = response;
                    }

                    @Override
                    public void onNext(byte[] data) {
                        buffer.write(data, 0, data.length); // ByteArrayOutputStream.write 不抛出 IOException
                    }

                    @Override
                    public void onError(Throwable t) {
                        httpResponse.status(500);
                    }

                    @Override
                    public void onComplete() {
                        byte[] body = buffer.toByteArray();
                        received.set(body);
                        httpResponse.send(body); // 正常返回后由框架收尾
                    }
                };
            }
        };
    }

    static class TestServer {
        final HttpServerImpl server;
        final int port;

        TestServer(HttpServerImpl server, int port) {
            this.server = server;
            this.port = port;
        }
    }
}
