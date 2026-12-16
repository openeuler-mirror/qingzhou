package qingzhou.http.client.impl;

import qingzhou.crypto.Cipher;
import qingzhou.crypto.Crypto;

import javax.net.ssl.*;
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
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// 客户端 TLS 的唯一归属：激活期一次性构建客户端身份与各信任工厂，运行期按请求挂载校验策略，不回落 JVM 全局默认。
final class ClientSsl {
    // 缓存上限：客户端动态传入不同证书集时防止无界增长
    private static final int MAX_TRUST_FACTORIES = 16;
    private static final Pattern PEM_CERTIFICATE = Pattern.compile(
            "-----BEGIN CERTIFICATE-----[\\s\\S]*?-----END CERTIFICATE-----");

    private final KeyManager[] clientKeyManagers;
    private final SSLSocketFactory standardFactory;
    private final HostnameVerifier standardVerifier;
    // 配置级 PEM 叠加信任工厂，未配置时为 null
    private final SSLSocketFactory configDefaultFactory;

    // 自定义信任证书的 SSLSocketFactory 缓存（按证书集内容缓存）：高频内网调用避免每次重建 KeyStore/SSLContext
    private final Map<List<X509Certificate>, SSLSocketFactory> trustFactories = new ConcurrentHashMap<>();
    // 显式调用 trustAllCertificates 时使用：信任所有证书且不校验主机名
    private volatile SSLSocketFactory trustAllFactory;
    private volatile boolean trustAllWarned;

    ClientSsl(Map<String, String> config, Crypto crypto) {
        // 激活体检：快照只防激活后污染，激活前全局 TLS 状态已被改写时拒绝启动，把静默 MITM 变成可见的激活失败
        requireNoTrustStoreProperties();
        String instanceDir = config.get("qingzhou.instance");
        // 客户端身份在激活期由实例配置快照一次，全工厂共用，运行期不读 JVM 系统属性
        this.clientKeyManagers = clientKeyManagers(config.get("ssl_keystore_path"),
                config.get("ssl_keystore_type"), config.get("ssl_keystore_password"), instanceDir, crypto);
        // 标准校验组件激活期快照：各路径显式挂载，防运行期改写 JVM 全局默认在闸门关闭时静默降级
        this.standardVerifier = requireDefaultHostnameVerifier();
        try {
            this.standardFactory = newSocketFactory(standardTrustManagers());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot initialize standard TLS trust components", e);
        }
        this.configDefaultFactory = configDefaultFactory(config.get("ssl_trusted_certificates_path"), instanceDir);
    }

    // 每请求挂载 TLS 校验策略：trustAll / 请求级证书锁定 / 配置级叠加信任 / 标准校验。
    void configure(HttpsURLConnection conn, X509Certificate[] trustedCertificates, boolean trustAll) throws GeneralSecurityException {
        if (trustAll) {
            // 信任所有证书且不校验主机名，存在中间人攻击风险，仅在受控环境使用
            if (!trustAllWarned) {
                trustAllWarned = true;
                System.err.println("WARNING: trustAllCertificates is enabled, hostname verification is skipped (MITM risk). Use only in controlled environments.");
            }
            conn.setSSLSocketFactory(trustAllFactory());
            conn.setHostnameVerifier((hostname, session) -> true);
            return;
        }

        conn.setHostnameVerifier(standardVerifier);
        if (trustedCertificates != null && trustedCertificates.length > 0) {
            conn.setSSLSocketFactory(trustFactory(trustedCertificates));
        } else if (configDefaultFactory != null) {
            conn.setSSLSocketFactory(configDefaultFactory);
        } else {
            conn.setSSLSocketFactory(standardFactory);
        }
    }

    // 全部 SSLSocketFactory 的唯一构建入口：统一挂载激活期快照的客户端身份，避免请求级路径丢失双向 TLS 身份。
    private SSLSocketFactory newSocketFactory(TrustManager... trustManagers) throws GeneralSecurityException {
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(clientKeyManagers, trustManagers, new SecureRandom());
        return sslContext.getSocketFactory();
    }

    // 类名取 JDK 默认实现（公共 API 的内部类，Java 8 实测）；JDK 升级换实现会误拒启动，届时按新默认实现更新——
    // 误拒的方向是拒绝启动，比静默降级安全
    private static HostnameVerifier requireDefaultHostnameVerifier() {
        HostnameVerifier verifier = HttpsURLConnection.getDefaultHostnameVerifier();
        if (verifier == null || !"javax.net.ssl.HttpsURLConnection$DefaultHostnameVerifier".equals(verifier.getClass().getName())) {
            throw new IllegalStateException("JVM default hostname verifier was replaced before activation ("
                    + (verifier == null ? "null" : verifier.getClass().getName())
                    + "); refuse to start to avoid silent TLS downgrade");
        }
        return verifier;
    }

    // 信任锚只认 JVM 默认信任库 + 实例 PEM：trustStore 系统属性可被同容器应用改写，激活前设置会污染标准信任源；
    // 自定义信任锚应走 ssl_trusted_certificates_path
    private static void requireNoTrustStoreProperties() {
        String[] names = {"javax.net.ssl.trustStore", "javax.net.ssl.trustStorePassword",
                "javax.net.ssl.trustStoreType", "javax.net.ssl.trustStoreProvider"};
        for (String name : names) {
            if (System.getProperty(name) != null) { // 属性值可能含口令，只透出属性名
                throw new IllegalStateException(name + " is set; custom trust anchors must use "
                        + "qingzhou-http-client.ssl_trusted_certificates_path instead");
            }
        }
    }

    private static TrustManager[] standardTrustManagers() throws GeneralSecurityException {
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init((KeyStore) null); // JVM 默认信任源（trustStore 系统属性已在激活期拒绝）
        return factory.getTrustManagers();
    }

    private SSLSocketFactory trustAllFactory() throws GeneralSecurityException {
        if (trustAllFactory == null) {
            synchronized (this) {
                if (trustAllFactory == null) {
                    X509TrustManager trustAll = new X509TrustManager() {
                        @Override
                        public void checkClientTrusted(X509Certificate[] x509Certificates, String s) {
                        }

                        @Override
                        public void checkServerTrusted(X509Certificate[] x509Certificates, String s) {
                        }

                        @Override
                        public X509Certificate[] getAcceptedIssuers() {
                            return new X509Certificate[0];
                        }
                    };
                    trustAllFactory = newSocketFactory(trustAll);
                }
            }
        }
        return trustAllFactory;
    }

    private SSLSocketFactory trustFactory(X509Certificate[] trustedCertificates) throws GeneralSecurityException {
        List<X509Certificate> key = Arrays.asList(trustedCertificates);
        SSLSocketFactory cached = trustFactories.get(key);
        if (cached != null) return cached;

        SSLSocketFactory factory = newSocketFactory(pinnedTrustManagers(trustedCertificates));
        if (trustFactories.size() >= MAX_TRUST_FACTORIES) {
            // 动态证书集场景防无界增长：按遍历序淘汰部分条目而非 clear 全表，避免在途连接的工厂集体失效重建
            int remove = trustFactories.size() / 4;
            for (List<X509Certificate> stale : trustFactories.keySet()) {
                if (remove-- <= 0) break;
                trustFactories.remove(stale);
            }
        }
        SSLSocketFactory prev = trustFactories.putIfAbsent(key, factory);
        return prev != null ? prev : factory;
    }

    private static TrustManager[] pinnedTrustManagers(X509Certificate[] certificates) throws GeneralSecurityException {
        try {
            KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
            keyStore.load(null, null);
            for (int i = 0; i < certificates.length; i++) {
                keyStore.setCertificateEntry("trusted" + i, certificates[i]);
            }
            TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init(keyStore);
            return factory.getTrustManagers();
        } catch (IOException e) {
            // 空流初始化内存密钥库不会发生 IO 错误，此处仅为满足受检异常契约
            throw new GeneralSecurityException("Cannot build trust store from certificates", e);
        }
    }

    private SSLSocketFactory configDefaultFactory(String trustedCertificatesPath, String instanceDir) {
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
            return newSocketFactory(combined);
        } catch (IOException | GeneralSecurityException | InvalidPathException e) {
            throw new IllegalArgumentException("Cannot load qingzhou-http-client.ssl_trusted_certificates_path '"
                    + trustedCertificatesPath + "': " + e.getMessage(), e);
        }
    }

    // 客户端身份取自实例配置而非 JVM 系统属性：系统属性可被同容器应用改写或读取，配置在激活期快照后不受运行期污染。
    private static KeyManager[] clientKeyManagers(String keystorePath, String keystoreType, String keystorePassword, String instanceDir, Crypto crypto) {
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