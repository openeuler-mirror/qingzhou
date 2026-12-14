package qingzhou.http.client.impl;

import java.security.KeyStore;
import java.security.cert.X509Certificate;

import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;
import qingzhou.http.client.HttpClient;

import static qingzhou.http.client.impl.HttpsTestSupport.*;

public class ConnectionFactoryTest {
    private static final String OTHER_KEYSTORE = "test-other.p12"; // 对照证书：CN=other，非服务端证书

    private KeyStore serverStore;
    private X509Certificate serverCertificate;

    @BeforeClass
    public void loadCertificates() throws Exception {
        serverStore = loadKeyStore(SERVER_KEYSTORE);
        serverCertificate = certificate(serverStore);
    }

    @Test
    public void noTrustedCertificates_selfSignedServer_handshakeFails() throws Exception {
        withSelfSignedServer((client, address, mismatchedAddress) -> {
            assertHandshakeFailure(client, client.buildRequest(address));
        });
    }

    @Test
    public void trustAllCertificates_selfSignedServerWithMismatchedHost_requestSucceeds() throws Exception {
        withSelfSignedServer((client, address, mismatchedAddress) -> {
            assertSuccess(client, client.buildRequest(mismatchedAddress).trustAllCertificates());
        });
    }

    @Test
    public void matchedTrustedCertificate_selfSignedServer_requestSucceeds() throws Exception {
        withSelfSignedServer((client, address, mismatchedAddress) -> {
            assertSuccess(client, client.buildRequest(address).trustedCertificates(serverCertificate));
        });
    }

    @Test
    public void unmatchedTrustedCertificate_selfSignedServer_handshakeFails() throws Exception {
        withSelfSignedServer((client, address, mismatchedAddress) -> {
            assertHandshakeFailure(client, client.buildRequest(address)
                    .trustedCertificates(certificate(loadKeyStore(OTHER_KEYSTORE))));
        });
    }

    @Test
    public void trustedCertificateHostnameMismatch_selfSignedServer_handshakeFails() throws Exception {
        withSelfSignedServer((client, address, mismatchedAddress) -> {
            assertHandshakeFailure(client, client.buildRequest(mismatchedAddress).trustedCertificates(serverCertificate));
        });
    }

    @Test
    public void trustedAndTrustAllRequests_sameClient_eachRequestIsolated() throws Exception {
        withSelfSignedServer((client, address, mismatchedAddress) -> {
            assertSuccess(client, client.buildRequest(address).trustedCertificates(serverCertificate));
            // 上一次请求的受信证书不应影响后续请求的校验策略
            assertSuccess(client, client.buildRequest(mismatchedAddress).trustAllCertificates());
        });
    }

    private interface RequestTest {
        void run(HttpClient client, String address, String mismatchedAddress) throws Exception;
    }

    private void withSelfSignedServer(RequestTest test) throws Exception {
        HttpClientImpl client = HttpClientImplTest.buildHttpClientImpl();
        try {
            withServer(serverStore, null, (address, mismatch) -> test.run(client, address, mismatch));
        } finally {
            client.deactivate();
        }
    }
}
