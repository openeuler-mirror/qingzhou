package qingzhou.http.client.impl;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.KeyStore;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javax.net.ssl.TrustManagerFactory;

import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;
import qingzhou.http.client.HttpClient;

import static qingzhou.http.client.impl.HttpsTestSupport.*;

public class ConfiguredCertificatesTest {
    private Path directory;
    private Path instance;
    private KeyStore firstStore;
    private KeyStore secondStore;

    @BeforeClass
    public void prepareCertificates() throws Exception {
        directory = Files.createTempDirectory("qingzhou-configured-trust-");
        instance = Files.createDirectory(instancePath(directory));
        firstStore = loadKeyStore(SERVER_KEYSTORE);
        // 三个服务端必须都匹配 localhost，避免主机名错误掩盖证书信任错误。
        generateStore(directory.resolve("second.p12"));
        generateStore(directory.resolve("third.p12"));
        secondStore = fileStore(directory.resolve("second.p12"));

        String first = pem(firstStore);
        String second = pem(secondStore);
        writePem("first.pem", first);
        writePem("second.pem", second);
        writePem("bundle.pem", first + second);
        writePem("bom.pem", "\uFEFF" + first);
        writePem("empty.pem", "");
        writePem("invalid.pem", "not a certificate");
        writePem("private-key.pem", "-----BEGIN PRIVATE KEY-----\nAA==\n-----END PRIVATE KEY-----\n");
        writePem("broken-tail.pem", first + "-----BEGIN CERTIFICATE-----\nnot-base64\n-----END CERTIFICATE-----\n");

        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        writeStore(trust, "empty-trust.p12");
        trust.setCertificateEntry("default-ca", certificate(firstStore));
        writeStore(trust, "default-trust.p12");
    }

    private static Path instancePath(Path directory) {
        try {
            return directory.resolve("实例 证书");
        } catch (InvalidPathException e) {
            // Linux 的 C 区域设置可能只允许 ASCII 文件名，仍保留带空格的路径覆盖。
            return directory.resolve("instance certs");
        }
    }

    @AfterClass(alwaysRun = true)
    public void removeCertificates() throws IOException {
        if (directory == null) return;
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) {
                Files.delete(path);
            }
        }
    }

    @Test
    public void configuredCertificate_relativePath_requestSucceeds() throws Exception {
        withClient(instance, "first.pem", client -> assertTrusted(client, firstStore));
    }

    @Test
    public void configuredBundle_absolutePath_acceptsEveryCertificate() throws Exception {
        withClient(instance, instance.resolve("bundle.pem").toString(), client -> {
            assertTrusted(client, firstStore);
            assertTrusted(client, secondStore);
        });
    }

    @Test
    public void configuredCertificate_utf8Bom_requestSucceeds() throws Exception {
        withClient(instance, "bom.pem", client -> assertTrusted(client, firstStore));
    }

    @Test
    public void blankConfiguration_untrustedPeer_stillRejected() throws Exception {
        withClient(instance, " \t ", client -> assertRejected(client, firstStore));
    }

    @DataProvider(name = "invalidCertificateFiles")
    public Object[][] invalidCertificateFiles() {
        return new Object[][]{{"missing.pem"}, {"empty.pem"}, {"invalid.pem"},
                {"private-key.pem"}, {"broken-tail.pem"}, {"."}};
    }

    @Test(dataProvider = "invalidCertificateFiles")
    public void invalidConfiguration_activationFails(String file) throws Exception {
        try {
            withClient(instance, file, client -> Assert.fail("无效证书文件不得被静默忽略：" + file));
        } catch (IllegalArgumentException error) {
            Assert.assertTrue(error.getMessage().contains("ssl_trusted_certificates_path"), error.toString());
            Assert.assertTrue(error.getMessage().contains(file), error.toString());
        }
    }

    @Test
    public void configuredCertificate_hostnameMismatch_stillRejected() throws Exception {
        withClient(instance, "first.pem", client -> withServer(firstStore, null, (address, mismatchedAddress) -> {
            assertSuccess(client, client.buildRequest(address));
            assertHandshakeFailure(client, client.buildRequest(mismatchedAddress));
        }));
    }

    @Test
    public void configuredCertificate_explicitTrustAll_stillRejected() throws Exception {
        withClient(instance, "first.pem", client -> {
            try {
                client.buildRequest("https://localhost/").trustAllCertificates();
                Assert.fail("配置可信证书不应解除显式 trust-all 禁令");
            } catch (IllegalStateException error) {
                Assert.assertTrue(error.getMessage().contains("trustAllCertificates is disabled"));
            }
        });
    }

    @Test
    public void requestCertificates_replaceConfiguredTrust() throws Exception {
        withClient(instance, "second.pem", client -> {
            withServer(secondStore, null, (address, mismatch) -> {
                assertSuccess(client, client.buildRequest(address));
                assertHandshakeFailure(client, client.buildRequest(address).trustedCertificates(certificate(firstStore)));
            });
            withServer(firstStore, null, (address, mismatch) ->
                    assertSuccess(client, client.buildRequest(address).trustedCertificates(certificate(firstStore))));
        });
    }

    @Test
    public void configuredClients_doNotShareDefaultTrust() throws Exception {
        withClient(instance, "first.pem", first ->
                withClient(instance, "second.pem", second -> assertIsolated(first, second)));
    }

    @Test
    public void changedFile_takesEffectOnlyForNewClient() throws Exception {
        writePem("reload.pem", pem(firstStore));
        withClient(instance, "reload.pem", before -> {
            writePem("reload.pem", pem(secondStore));
            withClient(instance, "reload.pem", after -> assertIsolated(before, after));
        });
    }

    private void assertIsolated(HttpClient first, HttpClient second) throws Exception {
        withServer(firstStore, null, (address, mismatch) -> {
            assertSuccess(first, first.buildRequest(address));
            assertHandshakeFailure(second, second.buildRequest(address));
        });
        withServer(secondStore, null, (address, mismatch) -> {
            assertSuccess(second, second.buildRequest(address));
            assertHandshakeFailure(first, first.buildRequest(address));
        });
    }

    @DataProvider(name = "jvmTrustStores")
    public Object[][] jvmTrustStores() {
        return new Object[][]{{"default-trust.p12"}, {"empty-trust.p12"}};
    }

    @Test(dataProvider = "jvmTrustStores")
    public void configuredTrust_preservesJvmDefault_inIsolatedProcess(String store) throws Exception {
        runIsolated(store, "trust");
    }

    @Test
    public void configuredTrust_preservesJvmClientIdentity() throws Exception {
        runIsolated("default-trust.p12", "mtls");
    }

    // JSSE 会缓存默认上下文，子进程隔离系统属性并保证首个握手使用指定的信任库及身份。
    private void runIsolated(String store, String mode) throws Exception {
        String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        ProcessBuilder command = new ProcessBuilder(executable("java"),
                "-Dfile.encoding=UTF-8",
                "-Djavax.net.ssl.trustStore=" + directory.resolve(store),
                "-Djavax.net.ssl.trustStoreType=PKCS12",
                "-cp", classPath, ConfiguredCertificatesTest.class.getName(), directory.toString(), mode);
        run(command, directory.resolve(store + "." + mode + ".log"));
    }

    public static void main(String[] args) throws Exception {
        Path directory = Paths.get(args[0]);
        Path instance = instancePath(directory);
        System.setProperty("javax.net.ssl.trustStorePassword", KEYSTORE_PASSWORD);
        KeyStore defaultStore = loadKeyStore(SERVER_KEYSTORE);
        if ("mtls".equals(args[1])) {
            verifyClientIdentity(directory, instance, defaultStore);
            return;
        }
        boolean isDefaultTrusted = System.getProperty("javax.net.ssl.trustStore").endsWith("default-trust.p12");
        KeyStore configuredStore = fileStore(directory.resolve("second.p12"));
        KeyStore untrustedStore = fileStore(directory.resolve("third.p12"));
        withClient(instance, "second.pem", client -> {
            assertTrusted(client, configuredStore);
            if (isDefaultTrusted) assertTrusted(client, defaultStore);
            else assertRejected(client, defaultStore);
            assertRejected(client, untrustedStore);
        });
    }

    private static void verifyClientIdentity(Path directory, Path instance, KeyStore serverStore) throws Exception {
        Path clientStore = directory.resolve("third.p12");
        System.setProperty("javax.net.ssl.keyStore", clientStore.toString());
        System.setProperty("javax.net.ssl.keyStoreType", "PKCS12");
        System.setProperty("javax.net.ssl.keyStorePassword", KEYSTORE_PASSWORD);

        KeyStore clientTrust = KeyStore.getInstance("PKCS12");
        clientTrust.load(null, null);
        clientTrust.setCertificateEntry("client", certificate(fileStore(clientStore)));
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(clientTrust);
        // 服务端只信任独立的客户端证书。两次分别启动监听，避免复用连接掩盖握手失败。
        for (String path : new String[]{"", "second.pem"}) {
            try {
                withClient(instance, path, client -> withServer(serverStore, trust.getTrustManagers(),
                        (address, mismatch) -> assertSuccess(client, client.buildRequest(address))));
            } catch (IOException e) {
                String stage = path.isEmpty() ? "JVM 默认配置" : "追加 PEM 后";
                throw new AssertionError(stage + "的双向 TLS 请求失败", e);
            }
        }
    }

    private interface ClientTest {
        void run(HttpClient client) throws Exception;
    }

    private static void withClient(Path instance, String certificates, ClientTest test) throws Exception {
        Map<String, String> config = new HashMap<>();
        config.put("allow_ssl_trust_all", "false");
        config.put("qingzhou.instance", instance.toString());
        config.put("ssl_trusted_certificates_path", certificates);
        HttpClientImpl client = new HttpClientImpl();
        client.init(config);
        try {
            test.run(client);
        } finally {
            client.deactivate();
        }
    }

    private static void assertTrusted(HttpClient client, KeyStore store) throws Exception {
        withServer(store, null, (address, mismatch) -> assertSuccess(client, client.buildRequest(address)));
    }

    private static void assertRejected(HttpClient client, KeyStore store) throws Exception {
        withServer(store, null, (address, mismatch) -> assertHandshakeFailure(client, client.buildRequest(address)));
    }

    private static String pem(KeyStore store) throws Exception {
        String encoded = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(certificate(store).getEncoded());
        return "-----BEGIN CERTIFICATE-----\n" + encoded + "\n-----END CERTIFICATE-----\n";
    }

    private void writePem(String name, String content) throws IOException {
        Files.write(instance.resolve(name), content.getBytes(StandardCharsets.UTF_8));
    }

    private static KeyStore fileStore(Path file) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream input = Files.newInputStream(file)) {
            store.load(input, KEYSTORE_PASSWORD.toCharArray());
        }
        return store;
    }

    private void writeStore(KeyStore store, String name) throws Exception {
        try (OutputStream output = Files.newOutputStream(directory.resolve(name))) {
            store.store(output, KEYSTORE_PASSWORD.toCharArray());
        }
    }

    private static void generateStore(Path file) throws Exception {
        ProcessBuilder command = new ProcessBuilder(executable("keytool"), "-genkeypair", "-alias", "server",
                "-dname", "CN=localhost", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                "-ext", "SAN=dns:localhost", "-storetype", "PKCS12", "-keystore", file.toString(),
                "-storepass:env", "QZ_TEST_STORE_PASSWORD", "-noprompt");
        command.environment().put("QZ_TEST_STORE_PASSWORD", KEYSTORE_PASSWORD);
        run(command, file.resolveSibling(file.getFileName() + ".log"));
    }

    private static String executable(String name) {
        String suffix = System.getProperty("os.name").startsWith("Windows") ? ".exe" : "";
        Path home = Paths.get(System.getProperty("java.home"));
        Path binary = home.resolve("bin").resolve(name + suffix);
        if (Files.isRegularFile(binary)) return binary.toString();
        return home.getParent().resolve("bin").resolve(name + suffix).toString();
    }

    private static void run(ProcessBuilder command, Path log) throws Exception {
        Process child = command.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            child.getOutputStream().close();
            Assert.assertTrue(child.waitFor(30, TimeUnit.SECONDS), "Test child process timed out: " + log);
            Assert.assertEquals(child.exitValue(), 0,
                    new String(Files.readAllBytes(log), StandardCharsets.UTF_8));
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor();
            }
        }
    }
}
