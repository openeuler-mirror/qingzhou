package qingzhou.http.client.impl;

import java.security.cert.X509Certificate;
import java.util.*;

import qingzhou.http.client.HttpMethod;
import qingzhou.http.client.Request;

class RequestImpl implements Request {
    private final boolean allowSslTrustAll;

    final String url;
    HttpMethod method;
    Map<String, String> headers;
    Map<String, String> params;
    byte[] body;
    Map<String, List<String>> files;
    X509Certificate[] trustedCertificates;
    int connectTimeout = 60 * 1000;
    int readTimeout = 10 * 60 * 1000;
    int maxBodySize = 64 * 1024 * 1024;
    
    private boolean trustAll;

    RequestImpl(String url, boolean allowSslTrustAll) {
        this.url = url;
        this.allowSslTrustAll = allowSslTrustAll;
    }

    @Override
    public Request method(HttpMethod method) {
        this.method = method;
        return this;
    }

    @Override
    public Request header(String key, String val) {
        if (headers == null) headers = new HashMap<>();
        headers.put(key, val);
        return this;
    }

    @Override
    public Request headers(Map<String, String> headers) {
        this.headers = headers;
        return this;
    }

    @Override
    public Request params(Map<String, String> params) {
        this.params = params;
        return this;
    }

    @Override
    public Request body(byte[] body) {
        this.body = body;
        return this;
    }

    @Override
    public Request files(Map<String, List<String>> files) {
        this.files = files;
        return this;
    }

    @Override
    public Request connectTimeout(int connectTimeout) {
        if (connectTimeout < 0) {
            throw new IllegalArgumentException("timeout can not be negative");
        }

        this.connectTimeout = connectTimeout;
        return this;
    }

    @Override
    public Request readTimeout(int readTimeout) {
        if (readTimeout < 0) {
            throw new IllegalArgumentException("timeout can not be negative");
        }

        this.readTimeout = readTimeout;
        return this;
    }

    @Override
    public Request trustedCertificates(X509Certificate... certificates) {
        // 防御性拷贝：调用方事后修改数组不得改变本请求的信任策略，缓存键也不得随之漂移
        this.trustedCertificates = certificates == null ? null : certificates.clone();
        return this;
    }

    @Override
    public Request trustAllCertificates() {
        // 明文 HTTP 无 TLS 校验可跳过：静默跳过而非按闸门报错，避免 http 端点的降级声明误伤连接
        if (!url.startsWith("https://")) return this;
        if (allowSslTrustAll) {
            trustAll = true;
            return this;
        }
        // 跳过证书与主机名校验属高危能力：须由运维显式开启配置，避免代码侧误用造成静默 MITM
        throw new IllegalStateException("trustAllCertificates is disabled, enable it with qingzhou-http-client.allow_ssl_trust_all=true");
    }

    @Override
    public Request trustAllCertificatesIfAllowed() {
        return allowSslTrustAll ? trustAllCertificates() : this;
    }

    // 证书优先：有受信证书集时信任所有不生效，没有证书才看信任所有；结果与设置顺序无关
    boolean isTrustAll() {
        return trustAll && (trustedCertificates == null || trustedCertificates.length == 0);
    }

    @Override
    public Request maxBodySize(int maxBodySize) {
        if (maxBodySize < 0) {
            throw new IllegalArgumentException("maxBodySize can not be negative");
        }

        this.maxBodySize = maxBodySize;
        return this;
    }
}
