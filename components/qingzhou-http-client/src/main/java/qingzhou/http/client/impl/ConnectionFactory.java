package qingzhou.http.client.impl;

import java.net.HttpURLConnection;
import java.net.ProtocolException;
import java.net.URL;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.ssl.*;

class ConnectionFactory {
    // 缓存上限：客户端动态传入不同证书集时防止无界增长
    private static final int MAX_TRUST_FACTORIES = 16;

    private static final ConnectionFactory instance = new ConnectionFactory();

    static ConnectionFactory getInstance() {
        return instance;
    }

    // 显式调用 trustAllCertificates 时使用：信任所有证书且不校验主机名
    private volatile SSLSocketFactory trustAllFactory;
    // 自定义信任证书的 SSLSocketFactory 缓存（按证书集内容缓存）：高频内网调用避免每次重建 KeyStore/SSLContext
    private final Map<List<X509Certificate>, SSLSocketFactory> trustFactories = new ConcurrentHashMap<>();
    private volatile boolean trustAllWarned;

    HttpURLConnection getConnection(String url, int connectTimeout, int readTimeout, X509Certificate[] trustedCertificates,
                                    boolean trustAll, SSLSocketFactory defaultSslSocketFactory) throws Exception {
        if (url == null || url.trim().isEmpty()) throw new IllegalArgumentException("url is missing");

        URL http = new URL(url);
        String protocol = http.getProtocol();
        if (!protocol.equals("http") && !protocol.equals("https")) {
            throw new IllegalArgumentException("unsupported protocol: " + protocol);
        }

        HttpURLConnection conn = (HttpURLConnection) http.openConnection();
        if (protocol.equals("https")) {
            configSsl((HttpsURLConnection) conn, trustedCertificates, trustAll, defaultSslSocketFactory);
        }

        setDefaultConfig(conn);
        conn.setConnectTimeout(connectTimeout);
        conn.setReadTimeout(readTimeout);

        return conn;
    }

    private void configSsl(HttpsURLConnection httpsConn, X509Certificate[] trustedCertificates, boolean trustAll,
                           SSLSocketFactory defaultSslSocketFactory) throws Exception {
        if (trustAll) {
            // 信任所有证书且不校验主机名，存在中间人攻击风险，仅在受控环境使用
            if (!trustAllWarned) {
                trustAllWarned = true;
                System.err.println("WARNING: trustAllCertificates is enabled, hostname verification is skipped (MITM risk). Use only in controlled environments.");
            }
            httpsConn.setSSLSocketFactory(getTrustAllFactory());
            httpsConn.setHostnameVerifier((hostname, session) -> true);
        } else if (trustedCertificates != null && trustedCertificates.length > 0) {
            httpsConn.setSSLSocketFactory(getTrustFactory(trustedCertificates));
        } else if (defaultSslSocketFactory != null) {
            httpsConn.setSSLSocketFactory(defaultSslSocketFactory);
        }
        // 其余情况使用 JVM 默认 CA 信任库校验
    }

    private SSLSocketFactory getTrustAllFactory() throws Exception {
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

    private SSLSocketFactory getTrustFactory(X509Certificate[] trustedCertificates) throws Exception {
        List<X509Certificate> key = Arrays.asList(trustedCertificates);
        SSLSocketFactory cached = trustFactories.get(key);
        if (cached != null) return cached;

        KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
        keyStore.load(null, null);
        for (int i = 0; i < trustedCertificates.length; i++) {
            keyStore.setCertificateEntry("trusted" + i, trustedCertificates[i]);
        }
        TrustManagerFactory trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagerFactory.init(keyStore);

        SSLSocketFactory factory = newSocketFactory(trustManagerFactory.getTrustManagers());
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

    private SSLSocketFactory newSocketFactory(TrustManager... trustManagers) throws Exception {
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, trustManagers, new SecureRandom());
        return sslContext.getSocketFactory();
    }

    private void setDefaultConfig(HttpURLConnection conn) throws ProtocolException {
        conn.setRequestMethod("POST");
        conn.setDoInput(true);
        conn.setDoOutput(true);
        conn.setUseCaches(false);
        conn.setRequestProperty("accept", "*/*");
        conn.setInstanceFollowRedirects(false);
        // 不强制 Connection: close，交由 JDK 默认 keep-alive 复用连接
    }
}
