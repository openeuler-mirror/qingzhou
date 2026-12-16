package qingzhou.http.client.impl;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.crypto.impl.CryptoImpl;
import qingzhou.http.client.HttpClient;
import qingzhou.http.client.HttpMethod;
import qingzhou.http.client.Request;
import qingzhou.http.client.Response;

public class ConnectionFactoryTest {
    private static final String KEYSTORE_PASSWORD = "qingzhou-test";
    private static final String SERVER_KEYSTORE = "test-server.p12"; // 服务端证书：CN=localhost
    private static final String OTHER_KEYSTORE = "test-other.p12"; // 对照证书：CN=other，非服务端证书
    private static final String MTLS_KEYSTORE = "test-mtls.p12"; // 双向 TLS 专用：CN=localhost，独立于其他用例避免工厂缓存交叉
    private static final String MATCH_HOST = "localhost"; // 与服务端证书 CN 一致的主机名

    @Test
    public void noTrustedCertificates_selfSignedServer_handshakeFails() throws Exception {
        withSelfSignedServer((mismatchHost, port) -> {
            // 配置关闭时默认才是标准校验；开启时 buildRequest 已默认信任所有，见 trustAllEnabled_byDefault 用例
            HttpClient client = HttpClientImplTest.buildHttpClientImpl(
                    Collections.singletonMap("allow_ssl_trust_all", "false"));
            try {
                client.send(client.buildRequest(url(MATCH_HOST, port)).method(HttpMethod.GET));
                Assert.fail("未指定受信证书时应按 JVM 默认 CA 校验，自签名服务端请求应当失败");
            } catch (Exception e) {
                Assert.assertTrue(isHandshakeFailure(e), "期望握手失败，实际异常：" + e);
            }
        });
    }

    @Test
    public void trustAllEnabled_byDefault_selfSignedServerWithMismatchedHost_requestSucceeds() throws Exception {
        withSelfSignedServer((mismatchHost, port) -> {
            HttpClient client = HttpClientImplTest.buildHttpClientImpl(); // allow_ssl_trust_all=true
            // 不做任何显式设置：buildRequest 按配置默认信任所有
            Response response = client.send(client.buildRequest(url(mismatchHost, port)).method(HttpMethod.GET));
            Assert.assertEquals(response.getStatus(), 200);
            Assert.assertEquals(new String(response.getBody(), StandardCharsets.UTF_8), "ok");
        });
    }

    @Test
    public void trustAllCertificates_selfSignedServerWithMismatchedHost_requestSucceeds() throws Exception {
        withSelfSignedServer((mismatchHost, port) -> {
            HttpClient client = HttpClientImplTest.buildHttpClientImpl();
            Response response = client.send(client.buildRequest(url(mismatchHost, port))
                    .method(HttpMethod.GET)
                    .trustAllCertificates());

            Assert.assertEquals(response.getStatus(), 200);
            Assert.assertEquals(new String(response.getBody(), StandardCharsets.UTF_8), "ok");
        });
    }

    @Test
    public void trustAllIfAllowed_enabled_selfSignedServerWithMismatchedHost_requestSucceeds() throws Exception {
        withSelfSignedServer((mismatchHost, port) -> {
            HttpClient client = HttpClientImplTest.buildHttpClientImpl(); // 测试默认配置 allow_ssl_trust_all=true
            Response response = client.send(client.buildRequest(url(mismatchHost, port))
                    .method(HttpMethod.GET)
                    .trustAllCertificatesIfAllowed());

            Assert.assertEquals(response.getStatus(), 200);
            Assert.assertEquals(new String(response.getBody(), StandardCharsets.UTF_8), "ok");
        });
    }

    @Test
    public void trustAllIfAllowed_disabled_selfSignedServer_handshakeFails() throws Exception {
        withSelfSignedServer((mismatchHost, port) -> {
            HttpClient client = HttpClientImplTest.buildHttpClientImpl(
                    Collections.singletonMap("allow_ssl_trust_all", "false"));
            try {
                client.send(client.buildRequest(url(MATCH_HOST, port))
                        .method(HttpMethod.GET)
                        .trustAllCertificatesIfAllowed());
                Assert.fail("未开启 allow_ssl_trust_all 时应保持标准校验且不抛配置异常，自签服务端请求应当握手失败");
            } catch (Exception e) {
                Assert.assertTrue(isHandshakeFailure(e), "期望握手失败，实际异常：" + e);
            }
        });
    }

    @Test
    public void trustedCertificatesAfterTrustAllIfAllowed_pinningOverridesConfigDefault() throws Exception {
        withSelfSignedServer((mismatchHost, port) -> {
            HttpClient client = HttpClientImplTest.buildHttpClientImpl();
            Response pinned = client.send(client.buildRequest(url(MATCH_HOST, port))
                    .method(HttpMethod.GET)
                    .trustAllCertificatesIfAllowed()
                    .trustedCertificates(certificate(SERVER_KEYSTORE)));
            Assert.assertEquals(pinned.getStatus(), 200);

            // 主机名校验仍生效，证明配置默认的信任所有已被显式锁定覆盖
            try {
                client.send(client.buildRequest(url(mismatchHost, port))
                        .method(HttpMethod.GET)
                        .trustAllCertificatesIfAllowed()
                        .trustedCertificates(certificate(SERVER_KEYSTORE)));
                Assert.fail("显式锁定覆盖配置默认后仍应校验主机名，请求应当失败");
            } catch (Exception e) {
                Assert.assertTrue(isHandshakeFailure(e), "期望主机名校验失败，实际异常：" + e);
            }
        });
    }

    @Test
    public void trustAllIfAllowedAfterTrustedCertificates_pinningPreservedNoConflict() throws Exception {
        withSelfSignedServer((mismatchHost, port) -> {
            HttpClient client = HttpClientImplTest.buildHttpClientImpl();
            Response pinned = client.send(client.buildRequest(url(MATCH_HOST, port))
                    .method(HttpMethod.GET)
                    .trustedCertificates(certificate(SERVER_KEYSTORE))
                    .trustAllCertificatesIfAllowed());
            Assert.assertEquals(pinned.getStatus(), 200);

            try {
                client.send(client.buildRequest(url(mismatchHost, port))
                        .method(HttpMethod.GET)
                        .trustedCertificates(certificate(SERVER_KEYSTORE))
                        .trustAllCertificatesIfAllowed());
                Assert.fail("配置默认不应覆盖先设置的显式锁定，主机名校验应仍然失败");
            } catch (Exception e) {
                Assert.assertTrue(isHandshakeFailure(e), "期望主机名校验失败，实际异常：" + e);
            }
        });
    }

    @Test
    public void trustedCertificatesAfterExplicitTrustAll_certificatesWin() throws Exception {
        withSelfSignedServer((mismatchHost, port) -> {
            HttpClient client = HttpClientImplTest.buildHttpClientImpl();
            Response pinned = client.send(client.buildRequest(url(MATCH_HOST, port))
                    .method(HttpMethod.GET)
                    .trustAllCertificates()
                    .trustedCertificates(certificate(SERVER_KEYSTORE)));
            Assert.assertEquals(pinned.getStatus(), 200);

            // 主机名校验仍生效，证明有证书时信任所有不生效
            try {
                client.send(client.buildRequest(url(mismatchHost, port))
                        .method(HttpMethod.GET)
                        .trustAllCertificates()
                        .trustedCertificates(certificate(SERVER_KEYSTORE)));
                Assert.fail("证书优先：有受信证书时信任所有不应生效，主机名校验应当失败");
            } catch (Exception e) {
                Assert.assertTrue(isHandshakeFailure(e), "期望主机名校验失败，实际异常：" + e);
            }
        });
    }

    @Test
    public void matchedTrustedCertificate_selfSignedServer_requestSucceeds() throws Exception {
        withSelfSignedServer((mismatchHost, port) -> {
            HttpClient client = HttpClientImplTest.buildHttpClientImpl();
            Response response = client.send(client.buildRequest(url(MATCH_HOST, port))
                    .method(HttpMethod.GET)
                    .trustedCertificates(certificate(SERVER_KEYSTORE)));

            Assert.assertEquals(response.getStatus(), 200);
            Assert.assertEquals(new String(response.getBody(), StandardCharsets.UTF_8), "ok");
        });
    }

    @Test
    public void unmatchedTrustedCertificate_selfSignedServer_handshakeFails() throws Exception {
        withSelfSignedServer((mismatchHost, port) -> {
            HttpClient client = HttpClientImplTest.buildHttpClientImpl();
            try {
                client.send(client.buildRequest(url(MATCH_HOST, port))
                        .method(HttpMethod.GET)
                        .trustedCertificates(certificate(OTHER_KEYSTORE)));
                Assert.fail("服务端证书不在受信证书内，请求应当失败");
            } catch (Exception e) {
                Assert.assertTrue(isHandshakeFailure(e), "期望握手失败，实际异常：" + e);
            }
        });
    }

    @Test
    public void trustedCertificateHostnameMismatch_selfSignedServer_handshakeFails() throws Exception {
        withSelfSignedServer((mismatchHost, port) -> {
            HttpClient client = HttpClientImplTest.buildHttpClientImpl();
            try {
                client.send(client.buildRequest(url(mismatchHost, port))
                        .method(HttpMethod.GET)
                        .trustedCertificates(certificate(SERVER_KEYSTORE)));
                Assert.fail("证书与主机名不匹配，请求应当失败");
            } catch (Exception e) {
                Assert.assertTrue(isHandshakeFailure(e), "期望主机名校验失败，实际异常：" + e);
            }
        });
    }

    @Test
    public void trustedCertificates_callerMutatesArrayAfterSet_requestUnaffected() throws Exception {
        withSelfSignedServer((mismatchHost, port) -> {
            HttpClient client = HttpClientImplTest.buildHttpClientImpl();
            X509Certificate[] certificates = new X509Certificate[]{certificate(SERVER_KEYSTORE)};
            Request request = client.buildRequest(url(MATCH_HOST, port))
                    .method(HttpMethod.GET)
                    .trustedCertificates(certificates);
            // 设置后调用方修改数组不得改变本请求的信任策略（防御性拷贝）
            certificates[0] = certificate(OTHER_KEYSTORE);
            Response response = client.send(request);
            Assert.assertEquals(response.getStatus(), 200);
        });
    }

    @Test
    public void trustedAndTrustAllRequests_sameClient_eachRequestIsolated() throws Exception {
        withSelfSignedServer((mismatchHost, port) -> {
            HttpClient client = HttpClientImplTest.buildHttpClientImpl();

            Response trusted = client.send(client.buildRequest(url(MATCH_HOST, port))
                    .method(HttpMethod.GET)
                    .trustedCertificates(certificate(SERVER_KEYSTORE)));
            Assert.assertEquals(trusted.getStatus(), 200);

            // 上一次请求的受信证书不应影响后续请求的校验策略
            Response trustAll = client.send(client.buildRequest(url(mismatchHost, port))
                    .method(HttpMethod.GET)
                    .trustAllCertificates());
            Assert.assertEquals(trustAll.getStatus(), 200);
        });
    }

    @Test
    public void explicitTrustAllAfterTrustedCertificates_certificatesWin() throws Exception {
        withSelfSignedServer((mismatchHost, port) -> {
            HttpClient client = HttpClientImplTest.buildHttpClientImpl();
            Response pinned = client.send(client.buildRequest(url(MATCH_HOST, port))
                    .method(HttpMethod.GET)
                    .trustedCertificates(certificate(SERVER_KEYSTORE))
                    .trustAllCertificates());
            Assert.assertEquals(pinned.getStatus(), 200);

            try {
                client.send(client.buildRequest(url(mismatchHost, port))
                        .method(HttpMethod.GET)
                        .trustedCertificates(certificate(SERVER_KEYSTORE))
                        .trustAllCertificates());
                Assert.fail("证书优先：先设置证书后调用 trustAllCertificates，主机名校验应仍然失败");
            } catch (Exception e) {
                Assert.assertTrue(isHandshakeFailure(e), "期望主机名校验失败，实际异常：" + e);
            }
        });
    }

    @Test
    public void emptyTrustedCertificates_trustAllCertificates_trustAllEffective() throws Exception {
        withSelfSignedServer((mismatchHost, port) -> {
            HttpClient client = HttpClientImplTest.buildHttpClientImpl();
            // 空数组视为未指定证书，不构成证书优先，信任所有生效
            Response response = client.send(client.buildRequest(url(mismatchHost, port))
                    .method(HttpMethod.GET)
                    .trustedCertificates()
                    .trustAllCertificates());
            Assert.assertEquals(response.getStatus(), 200);
        });
    }

    @Test
    public void requestLevelTrustedCertificates_mtlsServer_presentsClientIdentity() throws Exception {
        withMtlsServer((mismatchHost, port) -> {
            // 客户端身份来自实例配置（非 JVM 系统属性），请求级证书路径据此带上客户端证书
            HttpClient client = HttpClientImplTest.buildHttpClientImpl(mtlsClientIdentity());
            Response response = client.send(client.buildRequest(url(MATCH_HOST, port))
                    .method(HttpMethod.GET)
                    .trustedCertificates(certificate(MTLS_KEYSTORE)));

            Assert.assertEquals(response.getStatus(), 200);
            Assert.assertEquals(new String(response.getBody(), StandardCharsets.UTF_8), "mtls-ok");
        });
    }

    @Test
    public void encryptedKeystorePassword_mtlsServer_presentsClientIdentity() throws Exception {
        Path instanceDir = Files.createTempDirectory("qingzhou-http-client-test");
        try {
            Path conf = Files.createDirectories(instanceDir.resolve("conf"));
            // 全零密钥仅测试用：长度满足 256 位校验
            String key = Base64.getEncoder().encodeToString(new byte[32]);
            Files.write(conf.resolve("secret-key.properties"), ("global=" + key + "\n").getBytes(StandardCharsets.UTF_8));
            CryptoImpl crypto = new CryptoImpl();
            crypto.init(Collections.singletonMap("qingzhou.instance", instanceDir.toString()));

            Map<String, String> identity = mtlsClientIdentity();
            identity.put("ssl_keystore_password", crypto.getGlobalCipher().encrypt(KEYSTORE_PASSWORD));
            withMtlsServer((mismatchHost, port) -> {
                HttpClient client = HttpClientImplTest.buildHttpClientImpl(identity, crypto);
                Response response = client.send(client.buildRequest(url(MATCH_HOST, port))
                        .method(HttpMethod.GET)
                        .trustedCertificates(certificate(MTLS_KEYSTORE)));

                Assert.assertEquals(response.getStatus(), 200);
                Assert.assertEquals(new String(response.getBody(), StandardCharsets.UTF_8), "mtls-ok");
            });
        } finally {
            Files.deleteIfExists(instanceDir.resolve("conf").resolve("secret-key.properties"));
            Files.deleteIfExists(instanceDir.resolve("conf"));
            Files.deleteIfExists(instanceDir);
        }
    }

    @Test
    public void pollutedKeyStoreSystemProperty_configClientIdentity_unaffected() throws Exception {
        String oldStore = System.getProperty("javax.net.ssl.keyStore");
        String oldPassword = System.getProperty("javax.net.ssl.keyStorePassword");
        try {
            // 激活前污染系统属性：轻舟客户端身份只认实例配置，不应受其影响
            System.setProperty("javax.net.ssl.keyStore", "/nonexistent/keystore.p12");
            System.setProperty("javax.net.ssl.keyStorePassword", "wrong-password");
            withMtlsServer((mismatchHost, port) -> {
                HttpClient client = HttpClientImplTest.buildHttpClientImpl(mtlsClientIdentity());
                Response response = client.send(client.buildRequest(url(MATCH_HOST, port))
                        .method(HttpMethod.GET)
                        .trustedCertificates(certificate(MTLS_KEYSTORE)));
                Assert.assertEquals(response.getStatus(), 200);
            });
        } finally {
            restoreProperty("javax.net.ssl.keyStore", oldStore);
            restoreProperty("javax.net.ssl.keyStorePassword", oldPassword);
        }
    }

    @Test
    public void pollutedGlobalDefaults_defaultAndPinnedPaths_stillVerify() throws Exception {
        withSelfSignedServer((mismatchHost, port) -> {
            // 配置关闭才存在"默认标准校验"路径；先激活：快照干净的全局默认值
            HttpClient client = HttpClientImplTest.buildHttpClientImpl(
                    Collections.singletonMap("allow_ssl_trust_all", "false"));
            SSLSocketFactory oldFactory = HttpsURLConnection.getDefaultSSLSocketFactory();
            HostnameVerifier oldVerifier = HttpsURLConnection.getDefaultHostnameVerifier();
            try {
                HttpsURLConnection.setDefaultSSLSocketFactory(globalTrustAllFactory());
                HttpsURLConnection.setDefaultHostnameVerifier((hostname, session) -> true);

                try {
                    client.send(client.buildRequest(url(MATCH_HOST, port)).method(HttpMethod.GET));
                    Assert.fail("全局默认被污染后，默认路径仍应按标准信任源校验，自签服务端请求应当失败");
                } catch (Exception e) {
                    Assert.assertTrue(isHandshakeFailure(e), "期望握手失败，实际异常：" + e);
                }

                try {
                    client.send(client.buildRequest(url(mismatchHost, port)).method(HttpMethod.GET)
                            .trustedCertificates(certificate(SERVER_KEYSTORE)));
                    Assert.fail("全局主机名校验器被污染后，证书锁定路径仍应校验主机名，请求应当失败");
                } catch (Exception e) {
                    Assert.assertTrue(isHandshakeFailure(e), "期望主机名校验失败，实际异常：" + e);
                }
            } finally {
                HttpsURLConnection.setDefaultSSLSocketFactory(oldFactory);
                HttpsURLConnection.setDefaultHostnameVerifier(oldVerifier);
            }
        });
    }

    @Test
    public void pollutedHostnameVerifierBeforeActivation_activateFails() {
        HostnameVerifier old = HttpsURLConnection.getDefaultHostnameVerifier();
        try {
            HttpsURLConnection.setDefaultHostnameVerifier((hostname, session) -> true);
            try {
                HttpClientImplTest.buildHttpClientImpl();
                Assert.fail("激活前全局主机名校验器被替换时应拒绝启动，而非静默降级");
            } catch (IllegalStateException e) {
                Assert.assertTrue(e.getMessage().contains("hostname verifier"), "实际异常：" + e);
            }
        } finally {
            HttpsURLConnection.setDefaultHostnameVerifier(old);
        }
    }

    @Test
    public void trustStorePropertyBeforeActivation_activateFails() {
        String old = System.getProperty("javax.net.ssl.trustStore");
        try {
            System.setProperty("javax.net.ssl.trustStore", "/nonexistent/attacker-truststore.p12");
            try {
                HttpClientImplTest.buildHttpClientImpl();
                Assert.fail("trustStore 系统属性被设置时应拒绝启动并引导使用实例 PEM 配置");
            } catch (IllegalStateException e) {
                Assert.assertTrue(e.getMessage().contains("ssl_trusted_certificates_path"), "实际异常：" + e);
            }
        } finally {
            restoreProperty("javax.net.ssl.trustStore", old);
        }
    }

    private static SSLSocketFactory globalTrustAllFactory() throws Exception {
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, new TrustManager[]{new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }}, null);
        return sslContext.getSocketFactory();
    }

    private static SSLContext mtlsSslContext() throws Exception {
        KeyStore keyStore = loadKeyStore(MTLS_KEYSTORE);
        KeyManagerFactory keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagerFactory.init(keyStore, KEYSTORE_PASSWORD.toCharArray());
        TrustManagerFactory trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagerFactory.init(keyStore); // 服务端信任同一证书作为客户端 CA
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(keyManagerFactory.getKeyManagers(), trustManagerFactory.getTrustManagers(), null);
        return sslContext;
    }

    private void withMtlsServer(ServerTest test) throws Exception {
        HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(mtlsSslContext()) {
            @Override
            public void configure(HttpsParameters params) {
                SSLParameters sslParameters = getSSLContext().getDefaultSSLParameters();
                sslParameters.setNeedClientAuth(true); // 强制双向 TLS：服务端必须收到并校验客户端证书
                params.setSSLParameters(sslParameters);
            }
        });
        server.createContext("/", exchange -> {
            byte[] body = "mtls-ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        try {
            test.run(MATCH_HOST, server.getAddress().getPort());
        } finally {
            server.stop(0);
        }
    }

    private static Map<String, String> mtlsClientIdentity() throws Exception {
        Path keystoreFile = Paths.get(ConnectionFactoryTest.class.getClassLoader().getResource(MTLS_KEYSTORE).toURI());
        Map<String, String> config = new HashMap<>();
        config.put("ssl_keystore_path", keystoreFile.toString());
        config.put("ssl_keystore_type", "PKCS12");
        config.put("ssl_keystore_password", "plain:" + KEYSTORE_PASSWORD);
        return config;
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }

    private interface ServerTest {
        void run(String mismatchHost, int port) throws Exception;
    }

    private void withSelfSignedServer(ServerTest test) throws Exception {
        HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(serverSslContext()));
        server.createContext("/", exchange -> {
            byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        try {
            test.run("127.0.0.1", server.getAddress().getPort());
        } finally {
            server.stop(0);
        }
    }

    private static String url(String host, int port) {
        return "https://" + host + ":" + port + "/";
    }

    private static SSLContext serverSslContext() throws Exception {
        KeyStore keyStore = loadKeyStore(SERVER_KEYSTORE);
        KeyManagerFactory keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagerFactory.init(keyStore, KEYSTORE_PASSWORD.toCharArray());

        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(keyManagerFactory.getKeyManagers(), null, null);
        return sslContext;
    }

    private static X509Certificate certificate(String resourceName) throws Exception {
        KeyStore keyStore = loadKeyStore(resourceName);
        return (X509Certificate) keyStore.getCertificate(keyStore.aliases().nextElement());
    }

    private static KeyStore loadKeyStore(String resourceName) throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream input = ConnectionFactoryTest.class.getClassLoader().getResourceAsStream(resourceName)) {
            Assert.assertNotNull(input, resourceName + " is missing on the test classpath");
            keyStore.load(input, KEYSTORE_PASSWORD.toCharArray());
        }
        return keyStore;
    }

    private static boolean isHandshakeFailure(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof SSLException) return true;
        }
        return false;
    }
}
