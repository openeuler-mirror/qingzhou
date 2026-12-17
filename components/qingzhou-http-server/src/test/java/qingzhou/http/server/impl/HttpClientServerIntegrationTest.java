package qingzhou.http.server.impl;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.http.client.HttpClient;
import qingzhou.http.client.HttpMethod;
import qingzhou.http.client.Response;
import qingzhou.http.client.impl.HttpClientImpl;
import qingzhou.http.server.impl.TestServerSupport.TestServer;

/**
 * 端到端集成测试：验证 HttpClientImpl 发送的请求头和文件能被 HttpServerImpl 正确接收。
 * <p>
 * 注：本测试位于 qingzhou-http-server 模块，因该模块已以 test 范围依赖 qingzhou-http-client；
 * 若反向依赖则形成 Maven 循环依赖。
 */
public class HttpClientServerIntegrationTest {
    private static HttpClientImpl sharedClient;

    // 共享一个客户端并在 JVM 退出时释放线程池：逐个用例创建会持续堆积空闲线程
    static HttpClientImpl buildHttpClientImpl() throws Exception {
        synchronized (HttpClientServerIntegrationTest.class) {
            if (sharedClient == null) {
                HttpClientImpl httpClient = new HttpClientImpl();
                // logger 是 OSGI 注入的必需协作者：缺失时信任所有分支的告警会空指针
                HttpServerImplTest.setField(httpClient, "logger", TestServerSupport.newLogger());
                httpClient.init(new HashMap<String, String>() {{
                    put("allow_ssl_trust_all", "true");
                }});
                Runtime.getRuntime().addShutdownHook(new Thread(httpClient::deactivate));
                sharedClient = httpClient;
            }
            return sharedClient;
        }
    }

    @Test
    public void setHeader_send_serverReceivesHeader() throws Exception {
        TestServer testServer = startServer();
        int port = testServer.port;
        HttpServerImpl httpServer = testServer.server;
        try {
            String path = "/headerTest";
            httpServer.registerHttpHandler((request, response) ->
                    response.send("received: " + request.getHeader("X-Request-Id")).finish(), path, true);

            HttpClient client = buildHttpClientImpl();
            Response result = client.send(client.buildRequest("http://localhost:" + port + path)
                    .method(HttpMethod.GET)
                    .header("X-Request-Id", "request-123"));

            Assert.assertEquals(result.getStatus(), 200);
            Assert.assertEquals(new String(result.getBody(), StandardCharsets.UTF_8), "received: request-123");
        } finally {
            httpServer.stop();
        }
    }

    @Test
    public void setHeaders_send_serverReceivesAllHeaders() throws Exception {
        TestServer testServer = startServer();
        int port = testServer.port;
        HttpServerImpl httpServer = testServer.server;
        try {
            String path = "/headersTest";
            httpServer.registerHttpHandler((request, response) -> {
                String headerA = request.getHeader("Header-A");
                String headerB = request.getHeader("Header-B");
                String oldHeader = request.getHeader("Old-Header");
                response.send("A=" + headerA + ",B=" + headerB + ",Old=" + oldHeader).finish();
            }, path, true);

            Map<String, String> newHeaders = new HashMap<>();
            newHeaders.put("Header-A", "value-a");
            newHeaders.put("Header-B", "value-b");

            HttpClient client = buildHttpClientImpl();
            Response result = client.send(client.buildRequest("http://localhost:" + port + path)
                    .method(HttpMethod.GET)
                    .header("Old-Header", "old-value")
                    .headers(newHeaders));

            // headers(Map) 整体替换后，先前 header() 设置的头不再发送；服务端未收到时 getHeader 返回 null
            Assert.assertEquals(result.getStatus(), 200);
            Assert.assertEquals(new String(result.getBody(), StandardCharsets.UTF_8),
                    "A=value-a,B=value-b,Old=null");
        } finally {
            httpServer.stop();
        }
    }

    @Test
    public void setFiles_send_serverReceivesMultipartContent() throws Exception {
        File file1 = File.createTempFile("qingzhou-upload1-", ".txt");
        File file2 = File.createTempFile("qingzhou-upload2-", ".txt");
        try {
            Files.write(file1.toPath(), "file-content-one".getBytes(StandardCharsets.UTF_8));
            Files.write(file2.toPath(), "file-content-two".getBytes(StandardCharsets.UTF_8));

            TestServer testServer = startServer();
            int port = testServer.port;
            HttpServerImpl httpServer = testServer.server;
            try {
                String path = "/filesTest";
                AtomicReference<byte[]> receivedBody = new AtomicReference<>();
                httpServer.registerHttpHandler(TestServerSupport.bufferingEchoHandler(receivedBody), path, true);

                Map<String, List<String>> files = new HashMap<>();
                files.put("upload", Arrays.asList(file1.getAbsolutePath(), file2.getAbsolutePath()));
                Map<String, String> params = new HashMap<>();
                params.put("desc", "unit-test");

                HttpClient client = buildHttpClientImpl();
                Response result = client.send(client.buildRequest("http://localhost:" + port + path)
                        .method(HttpMethod.POST)
                        .files(files)
                        .params(params));

                Assert.assertEquals(result.getStatus(), 200);
                Assert.assertNotNull(receivedBody.get());
                String body = new String(receivedBody.get(), StandardCharsets.UTF_8);

                // 文本字段部分
                Assert.assertTrue(body.contains("Content-Disposition: form-data; name=\"desc\""), "text field part missing");
                Assert.assertTrue(body.contains("unit-test"), "text field value missing");

                // 文件部分：文件名、根据扩展名猜测的 Content-Type、文件内容
                Assert.assertTrue(body.contains("Content-Disposition: form-data; name=\"upload\"; filename=\"" + file1.getName() + "\""),
                        "first file part missing");
                Assert.assertTrue(body.contains("Content-Disposition: form-data; name=\"upload\"; filename=\"" + file2.getName() + "\""),
                        "second file part missing");
                Assert.assertTrue(body.contains("Content-Type: text/plain"), "guessed content type missing");
                Assert.assertTrue(body.contains("file-content-one"), "first file content missing");
                Assert.assertTrue(body.contains("file-content-two"), "second file content missing");
            } finally {
                httpServer.stop();
            }
        } finally {
            file1.delete();
            file2.delete();
        }
    }

    /**
     * 以端口 0 启动服务端，由操作系统分配空闲端口，避免固定端口冲突导致的偶发失败。
     */
    private TestServer startServer() throws Exception {
        return TestServerSupport.startServer();
    }
}
