package qingzhou.app.nacos;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * 列表行的 id 编码：把 Nacos 的复合定位键（命名空间 + 分组 + 名称）打包成一个无状态字符串。
 *
 * <p>Nacos 的配置与服务都不是单主键对象，写操作必须同时给出 namespace/group/dataId（或 serviceName），
 * 而平台只回传一个 id。把定位键编码进 id，show/update/delete 都能自解释，
 * 不再依赖"先翻列表再缓存"的隐式上下文（跨请求、翻页、直接打开详情都会丢缓存）。
 *
 * <p>编码用 Base64 URL 安全字母表且不带填充，可直接放进 URL 路径段。
 */
final class NacosLocator {
    private static final String SEPARATOR = "\u0001";
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private NacosLocator() {
    }

    static String encode(String... parts) {
        StringBuilder plain = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) plain.append(SEPARATOR);
            plain.append(parts[i] == null ? "" : parts[i]);
        }
        return ENCODER.encodeToString(plain.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 解码定位键，段数不符或非法 Base64 时抛出可读错误，避免带着空键去写 Nacos 造成误删。
     */
    static String[] decode(String id, int expectedParts) {
        if (id == null || id.trim().isEmpty()) {
            throw new IllegalArgumentException("记录标识为空，请从列表中重新进入该记录");
        }
        byte[] bytes;
        try {
            bytes = DECODER.decode(pad(id.trim()));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("记录标识格式非法: " + id, e);
        }
        String[] parts = new String(bytes, StandardCharsets.UTF_8).split(SEPARATOR, -1);
        if (parts.length != expectedParts) {
            throw new IllegalArgumentException("记录标识内容非法: " + id);
        }
        return parts;
    }

    private static String pad(String value) {
        int remainder = value.length() % 4;
        if (remainder == 0) return value;
        StringBuilder padded = new StringBuilder(value);
        for (int i = remainder; i < 4; i++) padded.append('=');
        return padded.toString();
    }
}
