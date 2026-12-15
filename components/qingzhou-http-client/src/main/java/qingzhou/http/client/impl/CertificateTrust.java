package qingzhou.http.client.impl;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.*;
import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.*;

import qingzhou.crypto.Cipher;
import qingzhou.crypto.Crypto;

final class CertificateTrust {
    private static final Pattern PEM_CERTIFICATE = Pattern.compile(
            "-----BEGIN CERTIFICATE-----[\\s\\S]*?-----END CERTIFICATE-----");

    private CertificateTrust() {
    }

    static SSLSocketFactory load(String trustedCertificatesPath, String instanceDir, KeyManager[] clientKeyManagers) {
        if (trustedCertificatesPath == null || trustedCertificatesPath.trim().isEmpty()) return null;

        try {
            Path path = Paths.get(trustedCertificatesPath.trim());
            if (!path.isAbsolute()) {
                path = Paths.get(instanceDir).resolve(path);
            }
            X509ExtendedTrustManager additional = trustManager(loadCertificates(path.normalize()));
            X509ExtendedTrustManager defaults = trustManager(null);
            // JSSE 的 PKIX 校验要求至少一个信任锚。默认库为空时由手动证书承担校验。
            X509ExtendedTrustManager combined = defaults.getAcceptedIssuers().length == 0
                    ? additional : new CombinedTrustManager(defaults, additional);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(clientKeyManagers, new TrustManager[]{combined}, null);
            return context.getSocketFactory();
        } catch (IOException | GeneralSecurityException | InvalidPathException e) {
            throw new IllegalArgumentException("Cannot load qingzhou-http-client.ssl_trusted_certificates_path '"
                    + trustedCertificatesPath + "': " + e.getMessage(), e);
        }
    }

    // 客户端身份取自实例配置而非 JVM 系统属性：系统属性可被同容器应用改写或读取，配置在激活期快照后不受运行期污染。
    static KeyManager[] clientKeyManagers(String keystorePath, String keystoreType, String keystorePassword, String instanceDir, Crypto crypto) {
        if (keystorePath == null || keystorePath.trim().isEmpty()) return null;

        String type = keystoreType == null || keystoreType.trim().isEmpty()
                ? "PKCS12" : keystoreType.trim().toUpperCase(Locale.ROOT);
        if (!"PKCS12".equals(type) && !"JKS".equals(type)) {
            throw new IllegalArgumentException("unsupported qingzhou-http-client.ssl_keystore_type: " + type + ", only PKCS12 or JKS is supported");
        }
        if (keystorePassword == null || keystorePassword.trim().isEmpty()) {
            throw new IllegalArgumentException("qingzhou-http-client.ssl_keystore_password is required when ssl_keystore_path is set");
        }
        // 口令数组用毕清零，不落日志
        char[] password = resolvePassword(keystorePassword, crypto);

        Path path = Paths.get(keystorePath.trim());
        if (!path.isAbsolute()) path = Paths.get(instanceDir).resolve(path);
        try (InputStream input = Files.newInputStream(path.normalize())) {
            KeyStore store = KeyStore.getInstance(type);
            store.load(input, password);
            KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            factory.init(store, password);
            return factory.getKeyManagers();
        } catch (IOException | GeneralSecurityException | InvalidPathException e) {
            throw new IllegalArgumentException("Cannot load qingzhou-http-client.ssl_keystore_path '" + keystorePath + "': " + e.getMessage(), e);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    // 与 server 侧一致：plain: 前缀显式声明明文（不触达全局密钥文件），否则按密文解密
    private static char[] resolvePassword(String configured, Crypto crypto) {
        String text = configured.trim();
        if (text.startsWith(Cipher.PLAIN_PREFIX_MARKER)) {
            text = text.substring(Cipher.PLAIN_PREFIX_MARKER.length());
        } else {
            text = crypto.getGlobalCipher().tryDecrypt(text, "qingzhou-http-client.ssl_keystore_password");
        }
        return text.toCharArray();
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
