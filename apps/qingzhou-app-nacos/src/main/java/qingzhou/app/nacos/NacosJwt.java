package qingzhou.app.nacos;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;

/**
 * 按 Nacos 内置鉴权插件的约定在本地签发 accessToken：载荷只有 sub 与 exp，签名段为
 * base64url(HMAC-SHA(header.payload))。
 * <p>
 * 密钥取自被管实例自身的配置，等价于该实例的管理员凭据，从而免去人工录入账号密码；
 * 每次请求重新签发，实例轮换密钥后自动跟随。
 * <p>
 * HMAC 直接用 {@link MessageDigest} 按 RFC 2104 实现，不用 javax.crypto：应用运行在 OSGi
 * bundle 内，javax.* 不在框架默认放行的系统包内，引用会抛 NoClassDefFoundError。
 */
final class NacosJwt {
    // Nacos 的解析器拿首段 base64 原值查算法表，头部必须是它内置的固定段，不能带 typ
    private static final String HS256_HEADER = "eyJhbGciOiJIUzI1NiJ9";
    private static final String HS384_HEADER = "eyJhbGciOiJIUzM4NCJ9";
    private static final String HS512_HEADER = "eyJhbGciOiJIUzUxMiJ9";
    private static final String SUBJECT = "nacos";
    // 与 Nacos 默认的 token 有效期一致
    private static final int TTL_SECONDS = 18000;
    private static final byte IPAD = 0x36;
    private static final byte OPAD = 0x5c;

    private NacosJwt() {
    }

    static String issue(String secretKey) {
        byte[] keyBytes = decodeSecretKey(secretKey);
        // 与 Nacos 一致：按密钥位数选择算法，短密钥用 HS256
        int keyBits = keyBytes.length * Byte.SIZE;
        String header;
        String digestName;
        if (keyBits < 384) {
            header = HS256_HEADER;
            digestName = "SHA-256";
        } else if (keyBits < 512) {
            header = HS384_HEADER;
            digestName = "SHA-384";
        } else {
            header = HS512_HEADER;
            digestName = "SHA-512";
        }

        long expiration = System.currentTimeMillis() / 1000 + TTL_SECONDS;
        String payload = base64Url(("{\"sub\":\"" + SUBJECT + "\",\"exp\":" + expiration + "}")
                .getBytes(StandardCharsets.UTF_8));
        String signingInput = header + "." + payload;
        return signingInput + "." + base64Url(hmacSha(signingInput, keyBytes, digestName));
    }

    // 与 Nacos 一致：配置值是 base64 编码的密钥，非法 base64 时按原文 ASCII 取字节
    private static byte[] decodeSecretKey(String secretKey) {
        try {
            return Base64.getDecoder().decode(secretKey);
        } catch (IllegalArgumentException e) {
            return secretKey.getBytes(StandardCharsets.US_ASCII);
        }
    }

    /**
     * RFC 2104：H((K' ^ opad) || H((K' ^ ipad) || text))，分组长度取摘要长度 64 字节 / 128 字节。
     */
    private static byte[] hmacSha(String text, byte[] keyBytes, String digestName) {
        MessageDigest digest = newDigest(digestName);
        int blockSize = digest.getDigestLength() == 64 ? 128 : 64;
        byte[] key = keyBytes.length > blockSize ? digest.digest(keyBytes) : keyBytes;

        byte[] inner = newDigest(digestName).digest(concat(xor(key, IPAD, blockSize), text.getBytes(StandardCharsets.US_ASCII)));
        // 摘要对象复用会隐式 reset，外层直接接着算
        digest.update(xor(key, OPAD, blockSize));
        return digest.digest(inner);
    }

    private static MessageDigest newDigest(String digestName) {
        try {
            return MessageDigest.getInstance(digestName);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("签发 Nacos accessToken 失败: " + digestName, e);
        }
    }

    // 密钥先补零到分组长度，再与 ipad/opad 逐字节异或
    private static byte[] xor(byte[] key, byte pad, int blockSize) {
        byte[] padded = Arrays.copyOf(key, blockSize);
        for (int i = 0; i < blockSize; i++) {
            padded[i] ^= pad;
        }
        return padded;
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] result = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }

    // JWT 各段为无填充的 URL 安全 base64
    private static String base64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
