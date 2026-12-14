package qingzhou.http.client.impl;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import javax.net.ssl.*;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import org.testng.Assert;
import qingzhou.http.client.HttpClient;
import qingzhou.http.client.HttpMethod;
import qingzhou.http.client.Request;
import qingzhou.http.client.Response;

final class HttpsTestSupport {
    static final String KEYSTORE_PASSWORD = "qingzhou-test";
    static final String SERVER_KEYSTORE = "test-server.p12"; // 服务端证书：CN=localhost

    private HttpsTestSupport() {
    }

    interface ServerTest {
        void run(String address, String mismatchedAddress) throws Exception;
    }

    static void withServer(KeyStore store, TrustManager[] clientTrust, ServerTest test) throws Exception {
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, KEYSTORE_PASSWORD.toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), clientTrust, null);

        HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(context) {
            @Override
            public void configure(HttpsParameters parameters) {
                SSLParameters ssl = getSSLContext().getDefaultSSLParameters();
                ssl.setNeedClientAuth(clientTrust != null);
                parameters.setSSLParameters(ssl);
            }
        });
        server.createContext("/", exchange -> {
            byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            test.run("https://localhost:" + port + "/", "https://127.0.0.1:" + port + "/");
        } finally {
            server.stop(0);
        }
    }

    static KeyStore loadKeyStore(String resourceName) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream input = HttpsTestSupport.class.getClassLoader().getResourceAsStream(resourceName)) {
            Assert.assertNotNull(input, resourceName + " is missing on the test classpath");
            store.load(input, KEYSTORE_PASSWORD.toCharArray());
        }
        return store;
    }

    static X509Certificate certificate(KeyStore store) throws Exception {
        return (X509Certificate) store.getCertificate(store.aliases().nextElement());
    }

    static void assertSuccess(HttpClient client, Request request) throws Exception {
        Response response = client.send(request.method(HttpMethod.GET));
        Assert.assertEquals(response.getStatus(), 200);
        Assert.assertEquals(new String(response.getBody(), StandardCharsets.UTF_8), "ok");
    }

    static void assertHandshakeFailure(HttpClient client, Request request) throws Exception {
        try {
            client.send(request.method(HttpMethod.GET));
            Assert.fail("未受信或主机名不匹配的服务端必须被拒绝");
        } catch (IOException error) {
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause instanceof SSLException) return;
            }
            throw error;
        }
    }
}
