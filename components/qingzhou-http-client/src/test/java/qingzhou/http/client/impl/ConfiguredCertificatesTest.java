package qingzhou.http.client.impl;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;
import qingzhou.http.client.HttpMethod;
import qingzhou.http.client.Request;
import qingzhou.http.client.Response;

public class ConfiguredCertificatesTest {
    // 仓库自带测试密钥库 test-server.p12 的固定口令。
    private static final char[] PASSWORD = "qingzhou-test".toCharArray();
    private Path directory;
    private Path instance;
    private KeyStore firstStore;
    private KeyStore secondStore;

    @BeforeClass
    public void prepareCertificates() throws Exception {
        directory = Files.createTempDirectory("qingzhou-configured-trust-");
        instance = Files.createDirectory(instancePath(directory));
        firstStore = resourceStore("test-server.p12");
        // JDK8命令行工具的本机字符集可能不同；先在ASCII目录生成，再保留中文路径的客户端加载验证。
        secondStore = generateStore(directory.resolve("second.p12"));
        generateStore(directory.resolve("third.p12"));
        writePem(instance.resolve("first.pem"), certificate(firstStore));
        writePem(instance.resolve("second.pem"), certificate(secondStore));
        writePem(instance.resolve("bundle.pem"), certificate(firstStore), certificate(secondStore));
        Files.write(instance.resolve("empty.pem"), new byte[0]);
        Files.write(instance.resolve("invalid.pem"), "not a certificate".getBytes(StandardCharsets.US_ASCII));
        Files.write(instance.resolve("private-key.pem"),
                "-----BEGIN PRIVATE KEY-----\nAA==\n-----END PRIVATE KEY-----\n".getBytes(StandardCharsets.US_ASCII));
        byte[] validPem = Files.readAllBytes(instance.resolve("first.pem"));
        byte[] bomPem = new byte[validPem.length + 3];
        bomPem[0] = (byte) 0xef;
        bomPem[1] = (byte) 0xbb;
        bomPem[2] = (byte) 0xbf;
        System.arraycopy(validPem, 0, bomPem, 3, validPem.length);
        Files.write(instance.resolve("bom.pem"), bomPem);
        String brokenTail = new String(validPem, StandardCharsets.US_ASCII)
                + "-----BEGIN CERTIFICATE-----\nnot-base64\n-----END CERTIFICATE-----\n";
        Files.write(instance.resolve("broken-tail.pem"), brokenTail.getBytes(StandardCharsets.US_ASCII));
        KeyStore defaultTrust = KeyStore.getInstance("PKCS12");
        defaultTrust.load(null, null);
        writeStore(defaultTrust, directory.resolve("empty-trust.p12"));
        defaultTrust.setCertificateEntry("default-ca", certificate(firstStore));
        writeStore(defaultTrust, directory.resolve("default-trust.p12"));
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
    public void removeCertificates() throws Exception {
        if (directory == null) return;
        Files.walkFileTree(directory, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path folder, IOException error) throws IOException {
                if (error != null) throw error;
                Files.delete(folder);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    @Test
    public void configuredCertificate_relativePath_requestSucceeds() throws Exception {
        HttpClientImpl client = client(instance, "first.pem");
        try {
            withServer(firstStore, address -> assertSuccess(client, address));
        } finally {
            client.deactivate();
        }
    }

    @Test
    public void configuredBundle_absolutePath_acceptsEveryCertificate() throws Exception {
        HttpClientImpl client = client(instance, instance.resolve("bundle.pem").toString());
        try {
            withServer(firstStore, address -> assertSuccess(client, address));
            withServer(secondStore, address -> assertSuccess(client, address));
        } finally {
            client.deactivate();
        }
    }

    @Test
    public void configuredCertificate_utf8Bom_requestSucceeds() throws Exception {
        HttpClientImpl client = client(instance, "bom.pem");
        try {
            withServer(firstStore, address -> assertSuccess(client, address));
        } finally {
            client.deactivate();
        }
    }

    @Test
    public void blankConfiguration_untrustedPeer_stillRejected() throws Exception {
        HttpClientImpl client = client(instance, " \t ");
        try {
            withServer(firstStore, address -> assertHandshakeFailure(client, client.buildRequest(address)));
        } finally {
            client.deactivate();
        }
    }

    @DataProvider(name = "invalidCertificateFiles")
    public Object[][] invalidCertificateFiles() {
        return new Object[][]{{"missing.pem"}, {"empty.pem"}, {"invalid.pem"},
                {"private-key.pem"}, {"broken-tail.pem"}, {"."}};
    }

    @Test(dataProvider = "invalidCertificateFiles")
    public void invalidConfiguration_activationFails(String file) {
        HttpClientImpl client = new HttpClientImpl();
        boolean isActivated = false;
        try {
            client.init(configuration(instance, file));
            isActivated = true;
            Assert.fail("无效证书文件不得被静默忽略：" + file);
        } catch (IllegalArgumentException error) {
            Assert.assertTrue(error.getMessage().contains("ssl_trusted_certificates_path"), error.toString());
            Assert.assertTrue(error.getMessage().contains(file), error.toString());
        } finally {
            if (isActivated) client.deactivate();
        }
    }

    @Test
    public void configuredCertificate_hostnameMismatch_stillRejected() throws Exception {
        HttpClientImpl client = client(instance, "first.pem");
        try {
            withServer(firstStore, address -> {
                assertSuccess(client, address);
                assertHandshakeFailure(client, client.buildRequest(address.replace("localhost", "127.0.0.1")));
            });
        } finally {
            client.deactivate();
        }
    }

    @Test
    public void configuredCertificate_explicitTrustAll_stillRejected() {
        HttpClientImpl client = client(instance, "first.pem");
        try {
            client.buildRequest("https://localhost/").trustAllCertificates();
            Assert.fail("配置可信证书不应解除显式trust-all禁令");
        } catch (IllegalStateException error) {
            Assert.assertTrue(error.getMessage().contains("trustAllCertificates is disabled"));
        } finally {
            client.deactivate();
        }
    }

    @Test
    public void requestCertificates_replaceConfiguredTrust() throws Exception {
        HttpClientImpl client = client(instance, "second.pem");
        try {
            withServer(secondStore, address -> {
                assertSuccess(client, address);
                assertHandshakeFailure(client, client.buildRequest(address).trustedCertificates(certificate(firstStore)));
            });
            withServer(firstStore, address -> {
                Response response = client.send(client.buildRequest(address).method(HttpMethod.GET)
                        .trustedCertificates(certificate(firstStore)));
                Assert.assertEquals(response.getStatus(), 200);
            });
        } finally {
            client.deactivate();
        }
    }

    @Test
    public void configuredClients_doNotShareDefaultTrust() throws Exception {
        HttpClientImpl first = client(instance, "first.pem");
        try {
            HttpClientImpl second = client(instance, "second.pem");
            try {
                withServer(firstStore, address -> {
                    assertSuccess(first, address);
                    assertHandshakeFailure(second, second.buildRequest(address));
                });
                withServer(secondStore, address -> {
                    assertSuccess(second, address);
                    assertHandshakeFailure(first, first.buildRequest(address));
                });
            } finally {
                second.deactivate();
            }
        } finally {
            first.deactivate();
        }
    }

    @Test
    public void changedFile_takesEffectOnlyForNewClient() throws Exception {
        Path reloadFile = instance.resolve("reload.pem");
        writePem(reloadFile, certificate(firstStore));
        HttpClientImpl before = client(instance, "reload.pem");
        try {
            writePem(reloadFile, certificate(secondStore));
            HttpClientImpl after = client(instance, "reload.pem");
            try {
                withServer(firstStore, address -> {
                    assertSuccess(before, address);
                    assertHandshakeFailure(after, after.buildRequest(address));
                });
                withServer(secondStore, address -> {
                    assertSuccess(after, address);
                    assertHandshakeFailure(before, before.buildRequest(address));
                });
            } finally {
                after.deactivate();
            }
        } finally {
            before.deactivate();
        }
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
                "-cp", classPath, ConfiguredCertificatesTest.class.getName(), directory.toString(),
                mode);
        run(command, directory.resolve(store + "." + mode + ".log"), 30);
    }

    public static void main(String[] args) throws Exception {
        Path directory = Paths.get(args[0]);
        Path instance = instancePath(directory);
        System.setProperty("javax.net.ssl.trustStorePassword", new String(PASSWORD));
        KeyStore defaultStore = resourceStore("test-server.p12");
        if ("mtls".equals(args[1])) {
            verifyClientIdentity(directory, instance, defaultStore);
            return;
        }
        boolean isDefaultTrusted = System.getProperty("javax.net.ssl.trustStore").endsWith("default-trust.p12");
        KeyStore configuredStore = fileStore(directory.resolve("second.p12"));
        KeyStore untrustedStore = fileStore(directory.resolve("third.p12"));
        HttpClientImpl client = client(instance, "second.pem");
        try {
            withServer(configuredStore, address -> assertSuccess(client, address));
            withServer(defaultStore, address -> {
                if (isDefaultTrusted) assertSuccess(client, address);
                else assertHandshakeFailure(client, client.buildRequest(address));
            });
            withServer(untrustedStore, address -> assertHandshakeFailure(client, client.buildRequest(address)));
        } finally {
            client.deactivate();
        }
    }

    private static void verifyClientIdentity(Path directory, Path instance, KeyStore serverStore) throws Exception {
        Path clientStore = directory.resolve("third.p12");
        System.setProperty("javax.net.ssl.keyStore", clientStore.toString());
        System.setProperty("javax.net.ssl.keyStoreType", "PKCS12");
        System.setProperty("javax.net.ssl.keyStorePassword", new String(PASSWORD));

        KeyStore clientTrust = KeyStore.getInstance("PKCS12");
        clientTrust.load(null, null);
        clientTrust.setCertificateEntry("client", certificate(fileStore(clientStore)));
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(clientTrust);
        // 服务端只信任独立的客户端证书。两次分别启动监听，避免复用连接掩盖握手失败。
        for (String path : new String[]{"", "second.pem"}) {
            HttpClientImpl client = client(instance, path);
            try {
                withServer(serverStore, trust.getTrustManagers(), address -> assertSuccess(client, address));
            } catch (IOException e) {
                String stage = path.isEmpty() ? "JVM 默认配置" : "追加 PEM 后";
                throw new AssertionError(stage + "的双向 TLS 请求失败", e);
            } finally {
                client.deactivate();
            }
        }
    }

    private static HttpClientImpl client(Path instance, String certificates) {
        HttpClientImpl client = new HttpClientImpl();
        client.init(configuration(instance, certificates));
        return client;
    }

    private static Map<String, String> configuration(Path instance, String certificates) {
        Map<String, String> config = new HashMap<>();
        config.put("allow_ssl_trust_all", "false");
        config.put("qingzhou.instance", instance.toString());
        config.put("ssl_trusted_certificates_path", certificates);
        return config;
    }

    private static void assertSuccess(HttpClientImpl client, String address) throws Exception {
        Response response = client.send(client.buildRequest(address).method(HttpMethod.GET));
        Assert.assertEquals(response.getStatus(), 200);
        Assert.assertEquals(new String(response.getBody(), StandardCharsets.UTF_8), "configured-trust");
    }

    private static void assertHandshakeFailure(HttpClientImpl client, Request request) throws Exception {
        try {
            client.send(request.method(HttpMethod.GET));
            Assert.fail("未受信或身份不匹配的对端必须被拒绝");
        } catch (IOException error) {
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause instanceof SSLException) return;
            }
            throw error;
        }
    }

    private interface ServerTest {
        void run(String address) throws Exception;
    }

    private static void withServer(KeyStore store, ServerTest test) throws Exception {
        withServer(store, null, test);
    }

    private static void withServer(KeyStore store, TrustManager[] clientTrust, ServerTest test) throws Exception {
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, PASSWORD);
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
            byte[] body = "configured-trust".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        try {
            test.run("https://localhost:" + server.getAddress().getPort() + "/");
        } finally {
            server.stop(0);
        }
    }

    private static KeyStore resourceStore(String name) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream input = ConfiguredCertificatesTest.class.getClassLoader().getResourceAsStream(name)) {
            Assert.assertNotNull(input, "Missing test resource: " + name);
            store.load(input, PASSWORD);
        }
        return store;
    }

    private static KeyStore fileStore(Path file) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream input = Files.newInputStream(file)) {
            store.load(input, PASSWORD);
        }
        return store;
    }

    private static void writeStore(KeyStore store, Path file) throws Exception {
        try (OutputStream output = Files.newOutputStream(file)) {
            store.store(output, PASSWORD);
        }
    }

    private static KeyStore generateStore(Path file) throws Exception {
        ProcessBuilder command = new ProcessBuilder(executable("keytool"), "-genkeypair", "-alias", "server",
                "-dname", "CN=localhost", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                "-ext", "SAN=dns:localhost", "-storetype", "PKCS12", "-keystore", file.toString(),
                "-storepass:env", "QZ_TEST_STORE_PASSWORD", "-noprompt");
        command.environment().put("QZ_TEST_STORE_PASSWORD", new String(PASSWORD));
        run(command, file.resolveSibling(file.getFileName() + ".log"), 30);
        return fileStore(file);
    }

    private static String executable(String name) {
        String suffix = System.getProperty("os.name").startsWith("Windows") ? ".exe" : "";
        Path home = Paths.get(System.getProperty("java.home"));
        Path binary = home.resolve("bin").resolve(name + suffix);
        if (Files.isRegularFile(binary)) return binary.toString();
        return home.getParent().resolve("bin").resolve(name + suffix).toString();
    }

    private static void run(ProcessBuilder command, Path log, int timeoutSeconds) throws Exception {
        Process process = command.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            process.getOutputStream().close();
            Assert.assertTrue(process.waitFor(timeoutSeconds, TimeUnit.SECONDS), "Test child process timed out: " + log);
            Assert.assertEquals(process.exitValue(), 0,
                    new String(Files.readAllBytes(log), StandardCharsets.UTF_8));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor();
            }
        }
    }

    private static X509Certificate certificate(KeyStore store) throws Exception {
        return (X509Certificate) store.getCertificate(store.aliases().nextElement());
    }

    private static void writePem(Path file, X509Certificate... certificates) throws Exception {
        StringBuilder pem = new StringBuilder();
        for (X509Certificate certificate : certificates) {
            pem.append("-----BEGIN CERTIFICATE-----\n")
                    .append(Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(certificate.getEncoded()))
                    .append("\n-----END CERTIFICATE-----\n");
        }
        Files.write(file, pem.toString().getBytes(StandardCharsets.US_ASCII));
    }
}
