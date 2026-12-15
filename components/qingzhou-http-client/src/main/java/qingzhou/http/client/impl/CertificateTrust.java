package qingzhou.http.client.impl;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

final class CertificateTrust {
    private static final Pattern PEM_CERTIFICATE = Pattern.compile(
            "-----BEGIN CERTIFICATE-----[\\s\\S]*?-----END CERTIFICATE-----");

    private CertificateTrust() {
    }

    static SSLSocketFactory load(Map<String, String> config) {
        String configuredPath = config.get("ssl_trusted_certificates_path");
        if (configuredPath == null || configuredPath.trim().isEmpty()) return null;

        try {
            Path path = Paths.get(configuredPath.trim());
            if (!path.isAbsolute()) {
                path = Paths.get(config.get("qingzhou.instance")).resolve(path);
            }
            X509ExtendedTrustManager additional = trustManager(loadCertificates(path.normalize()));
            X509ExtendedTrustManager defaults = trustManager(null);
            // JSSE 的 PKIX 校验要求至少一个信任锚。默认库为空时由手动证书承担校验。
            X509ExtendedTrustManager combined = defaults.getAcceptedIssuers().length == 0
                    ? additional : new CombinedTrustManager(defaults, additional);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(clientKeyManagers(), new TrustManager[]{combined}, null);
            return context.getSocketFactory();
        } catch (IOException | GeneralSecurityException | InvalidPathException e) {
            throw new IllegalArgumentException("Cannot load qingzhou-http-client.ssl_trusted_certificates_path '"
                    + configuredPath + "': " + e.getMessage(), e);
        }
    }

    // 独立的 SSLContext 不会自动加载 JVM 为双向 TLS 配置的客户端身份。
    private static KeyManager[] clientKeyManagers() {
        String path = System.getProperty("javax.net.ssl.keyStore", "");
        String type = System.getProperty("javax.net.ssl.keyStoreType");
        if (path.isEmpty() && type == null) return null;
        if (type == null) type = KeyStore.getDefaultType();
        String provider = System.getProperty("javax.net.ssl.keyStoreProvider", "");
        boolean isPkcs11 = "PKCS11".equalsIgnoreCase(type);
        if (isPkcs11 && !"NONE".equals(path)) {
            throw new IllegalArgumentException("javax.net.ssl.keyStore must be NONE for PKCS11");
        }
        String value = System.getProperty("javax.net.ssl.keyStorePassword", "");
        char[] password = value.isEmpty() ? null : value.toCharArray();
        try {
            KeyStore store = null;
            if (!type.isEmpty()) {
                store = provider.isEmpty() ? KeyStore.getInstance(type) : KeyStore.getInstance(type, provider);
                // Windows-MY 等系统密钥库不从文件加载。
                boolean hasFile = !path.isEmpty() && !"NONE".equals(path);
                try (InputStream input = hasFile ? Files.newInputStream(Paths.get(path)) : null) {
                    store.load(input, password);
                }
            }
            KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            factory.init(store, isPkcs11 ? null : password);
            return factory.getKeyManagers();
        } catch (IOException | GeneralSecurityException | InvalidPathException e) {
            throw new IllegalArgumentException("Cannot load TLS client identity from javax.net.ssl.keyStore", e);
        } finally {
            if (password != null) Arrays.fill(password, '\0');
        }
    }

    private static KeyStore loadCertificates(Path path) throws IOException, GeneralSecurityException {
        String pem = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
        if (pem.startsWith("\uFEFF")) pem = pem.substring(1);
        CertificateFactory certificates = CertificateFactory.getInstance("X.509");
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        Matcher blocks = PEM_CERTIFICATE.matcher(pem);
        int end = 0;
        int count = 0;
        while (blocks.find()) {
            // 只接受证书块和空白，避免正确证书后的损坏内容或私钥被解析器静默忽略。
            if (!pem.substring(end, blocks.start()).trim().isEmpty()) {
                throw new CertificateException("Unexpected content outside PEM certificate blocks");
            }
            try (ByteArrayInputStream input = new ByteArrayInputStream(blocks.group().getBytes(StandardCharsets.UTF_8))) {
                store.setCertificateEntry("certificate-" + count++, certificates.generateCertificate(input));
            }
            end = blocks.end();
        }
        if (count == 0 || !pem.substring(end).trim().isEmpty()) {
            throw new CertificateException("Expected one or more complete X.509 PEM certificates");
        }
        return store;
    }

    private static X509ExtendedTrustManager trustManager(KeyStore store) throws GeneralSecurityException {
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(store);
        for (TrustManager manager : factory.getTrustManagers()) {
            // 必须保留连接上下文，基础接口无法承担HTTPS端点身份和连接算法约束检查。
            if (manager instanceof X509ExtendedTrustManager) return (X509ExtendedTrustManager) manager;
        }
        throw new GeneralSecurityException("The TLS provider must supply an X509ExtendedTrustManager");
    }

    private interface CertificateCheck {
        void check(X509ExtendedTrustManager manager) throws CertificateException;
    }

    private static final class CombinedTrustManager extends X509ExtendedTrustManager {
        private final X509ExtendedTrustManager defaults;
        private final X509ExtendedTrustManager additional;

        private CombinedTrustManager(X509ExtendedTrustManager defaults, X509ExtendedTrustManager additional) {
            this.defaults = defaults;
            this.additional = additional;
        }

        private void checkTrusted(CertificateCheck check) throws CertificateException {
            try {
                check.check(defaults);
            } catch (CertificateException rejectedByDefaults) {
                try {
                    check.check(additional);
                } catch (CertificateException rejectedByAdditional) {
                    rejectedByAdditional.addSuppressed(rejectedByDefaults);
                    throw rejectedByAdditional;
                }
            }
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            checkTrusted(manager -> manager.checkClientTrusted(chain, authType));
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            checkTrusted(manager -> manager.checkServerTrusted(chain, authType));
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            checkTrusted(manager -> manager.checkClientTrusted(chain, authType, socket));
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            checkTrusted(manager -> manager.checkServerTrusted(chain, authType, socket));
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            checkTrusted(manager -> manager.checkClientTrusted(chain, authType, engine));
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            checkTrusted(manager -> manager.checkServerTrusted(chain, authType, engine));
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            X509Certificate[] first = defaults.getAcceptedIssuers();
            X509Certificate[] second = additional.getAcceptedIssuers();
            X509Certificate[] combined = Arrays.copyOf(first, first.length + second.length);
            System.arraycopy(second, 0, combined, first.length, second.length);
            return combined;
        }
    }
}
