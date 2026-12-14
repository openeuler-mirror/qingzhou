package qingzhou.app.zookeeper.service;

import java.math.BigDecimal;
import java.util.*;

import qingzhou.api.ModelBase;
import qingzhou.app.zookeeper.ZookeeperApp;
import qingzhou.app.zookeeper.util.Util;
import qingzhou.http.client.HttpMethod;

/**
 * 调用 Zookeeper admin server 命令接口的公共基类：统一元数据读取、版本校验、HTTP 请求与结果格式化。
 */
public abstract class AbstractZkCommandService extends ModelBase {
    // admin server 可能已挂但不拒绝连接：不显式指定就会落到默认的 60s 连接 / 10 分钟读取，
    // 单次监视调用可把采集线程占住数分钟
    private static final int CONNECT_TIMEOUT_MILLIS = 3000;
    private static final int READ_TIMEOUT_MILLIS = 5000;

    /**
     * admin 命令接口的子路径，如 configuration/server_stats/connections；无需访问 admin server 的模型不覆写。
     */
    protected String getSubPath() {
        return null;
    }

    protected String findMetaDataProperties(String key) {
        Properties metadata = ZookeeperApp.metadata;
        if (metadata == null) {
            return null;
        }
        return metadata.getProperty(key);
    }

    /**
     * 校验 Zookeeper 版本不低于 3.5.0 且已开启 admin server
     */
    protected void checkJetty() {
        String version = findMetaDataProperties(ZookeeperApp.METADATA_VERSION_KEY);
        if (!Util.comparativeVersion(version)) {
            throw new RuntimeException("This function cannot be used if the version is earlier than 3.5.0");
        }
        String url = findMetaDataProperties(ZookeeperApp.METADATA_COMMANDS_KEY);
        if (Util.isBlank(url)) {
            throw new RuntimeException("admin.enableServer is not enabled");
        }
    }

    protected String buildUrl() {
        return findMetaDataProperties(ZookeeperApp.METADATA_COMMANDS_KEY) + "/" + getSubPath();
    }

    /**
     * 向 Zookeeper admin server 发起 GET 请求并解析 JSON 响应
     */
    @SuppressWarnings("unchecked")
    protected Map<String, Object> sendHttp() throws Exception {
        String url = buildUrl();
        if (ZookeeperApp.logger.isDebugEnabled()) {
            ZookeeperApp.logger.debug("send url " + url);
        }
        String data = ZookeeperApp.sendHttp(ZookeeperApp.httpClient.buildRequest(url)
                .connectTimeout(CONNECT_TIMEOUT_MILLIS)
                .readTimeout(READ_TIMEOUT_MILLIS)
                .method(HttpMethod.GET));
        if (Util.notBlank(data)) {
            return ZookeeperApp.json.fromJson(data, HashMap.class);
        }
        return new HashMap<>();
    }

    /**
     * 将响应值统一转为字符串并过滤 null；浮点数去除多余小数尾零。
     */
    protected static Map<String, String> convertValuesToString(Map<String, Object> map) {
        Map<String, String> result = new HashMap<>(map.size());
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            Object value = entry.getValue();
            if (value == null) {
                continue;
            }
            if (value instanceof Double) {
                result.put(entry.getKey(), new BigDecimal((Double) value).stripTrailingZeros().toPlainString());
            } else {
                result.put(entry.getKey(), String.valueOf(value));
            }
        }
        return result;
    }
}
