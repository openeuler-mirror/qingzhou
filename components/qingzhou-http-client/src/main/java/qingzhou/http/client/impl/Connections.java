package qingzhou.http.client.impl;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.ProtocolException;
import java.net.URL;

// 纯传输：打开连接并设默认头与超时，不涉及 TLS（TLS 由 ClientSsl 负责）。
final class Connections {
    private Connections() {
    }

    static HttpURLConnection open(String url, int connectTimeout, int readTimeout) throws IOException {
        if (url == null || url.trim().isEmpty()) throw new IllegalArgumentException("url is missing");

        URL http = new URL(url);
        String protocol = http.getProtocol();
        if (!protocol.equals("http") && !protocol.equals("https")) {
            throw new IllegalArgumentException("unsupported protocol: " + protocol);
        }

        HttpURLConnection conn = (HttpURLConnection) http.openConnection();
        setDefaultConfig(conn);
        conn.setConnectTimeout(connectTimeout);
        conn.setReadTimeout(readTimeout);
        return conn;
    }

    private static void setDefaultConfig(HttpURLConnection conn) throws ProtocolException {
        conn.setRequestMethod("POST");
        conn.setDoInput(true);
        conn.setDoOutput(true);
        conn.setUseCaches(false);
        conn.setRequestProperty("accept", "*/*");
        conn.setInstanceFollowRedirects(false);
        // 不强制 Connection: close，交由 JDK 默认 keep-alive 复用连接
    }
}