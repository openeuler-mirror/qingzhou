package qingzhou.http.client;

import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;

public interface Request {
    Request method(HttpMethod method);

    Request header(String key, String val);

    Request headers(Map<String, String> headers);

    Request params(Map<String, String> params);

    Request body(byte[] body);

    Request files(Map<String, List<String>> files);

    /**
     * Sets a specified timeout value, in milliseconds,
     * to be used when opening a communications link to the resource referenced by this URLConnection.
     * If the timeout expires before the connection can be established, a java.net.SocketTimeoutException is raised.
     * A timeout of zero is interpreted as an infinite timeout.
     */
    Request connectTimeout(int connectTimeout);

    /**
     * Sets the read timeout to a specified timeout, in milliseconds.
     * A non-zero value specifies the timeout when reading from Input stream when a connection is established to a resource.
     * If the timeout expires before there is data available for read, a java.net.SocketTimeoutException is raised.
     * A timeout of zero is interpreted as an infinite timeout.
     */
    Request readTimeout(int readTimeout);

    /**
     * 指定本次请求信任的服务端证书。
     * 正常校验时，非空证书集是本次请求唯一的信任来源，仍校验主机名。
     * 未指定或传入空数组时，使用 JVM 默认信任来源及实例配置的附加证书。
     * 与 trustAllCertificates() 互斥（空数组除外），任一顺序同时设置均抛出 IllegalStateException。
     */
    Request trustedCertificates(X509Certificate... certificates);

    /**
     * 跳过证书和主机名校验，存在中间人攻击风险，默认禁用。自签证书可通过实例 PEM 或 trustedCertificates 指定。
     * 与非空的 trustedCertificates(...) 互斥，任一顺序同时设置均抛出 IllegalStateException。
     */
    Request trustAllCertificates();

    /**
     * 供中心与 agent 间内部通道使用：是否跳过校验由实例配置 qingzhou-http-client.allow_ssl_trust_all 统一决定，
     * 调用方不感知配置。开启时等效 trustAllCertificates()（互斥约束相同）；未开启或非 HTTPS 时保持标准校验，不抛异常。
     */
    Request trustAllCertificatesIfAllowed();

    /**
     * 响应体大小上限（字节），同步与流式读取均受限。
     * 超限抛 IOException：同步模式由 send() 直接抛出，流式模式经 ClientListener.onError 上报。
     * 0 表示不限制，默认 64MB。
     */
    Request maxBodySize(int maxBodySize);
}
