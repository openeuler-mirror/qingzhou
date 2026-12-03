package qingzhou.crypto.impl;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.crypto.Base32Coder;

public class Base32CoderImplTest {
    // Base32合法字符正则：仅大写A-Z、数字2-7、填充符=
    private static final Pattern BASE32_VALID_REGEX = Pattern.compile("^[A-Z2-7=]*$");
    // 文本 "test" 标准Base32编码（4字节 → ORSXG5A=），解码结果固定为 test
    private static final String TEST_BASE32 = "ORSXG5A=";
    // 小写版本
    private static final String TEST_BASE32_LOWER = "orsxg5a=";
    // 混入非法字符版本（0/1/8/9）
    private static final String TEST_BASE32_DIRTY = "OR01S89XG5A=";

    private Base32Coder getBase32Coder() {
        return CryptoImplTest.getCryptoImpl().getBase32Coder();
    }

    // ===================== encode(byte[]) 编码测试 =====================
    @Test
    public void dataNull_encode_returnNull() {
        Base32Coder coder = getBase32Coder();
        Assert.assertNull(coder.encode(null));
    }

    @Test
    public void dataEmptyByteArray_encode_returnEmptyString() {
        Base32Coder coder = getBase32Coder();
        byte[] emptyBytes = new byte[0];
        String result = coder.encode(emptyBytes);
        Assert.assertEquals(result, "");
    }

    @Test
    public void dataNormalByteArray_encode_returnStandardBase32() {
        Base32Coder coder = getBase32Coder();
        // "test" 的标准Base32编码为 ORSXG5A=
        byte[] sourceData = "test".getBytes(StandardCharsets.UTF_8);
        String encodeResult = coder.encode(sourceData);
        Assert.assertEquals(encodeResult, TEST_BASE32);
    }

    @Test
    public void dataSingleByte_encode_returnValidBase32() {
        Base32Coder coder = getBase32Coder();
        byte[] sourceData = new byte[]{0x66};  // 单字节 'f'
        String encodeResult = coder.encode(sourceData);
        Assert.assertEquals(encodeResult, "MY======");
        boolean charMatch = BASE32_VALID_REGEX.matcher(encodeResult).matches();
        Assert.assertTrue(charMatch, "编码字符串包含非法Base32字符");
    }

    @Test
    public void dataVariousByteArrays_encode_onlyValidBase32Char() {
        Base32Coder coder = getBase32Coder();
        byte[][] testDatas = {
                "Hello".getBytes(StandardCharsets.UTF_8),
                "Base32".getBytes(StandardCharsets.UTF_8),
                "12345".getBytes(StandardCharsets.UTF_8),
                new byte[]{0x00, 0x01, 0x02, 0x7F, (byte) 0xFF},
                new byte[]{0x41, 0x42, 0x43},
                "".getBytes(StandardCharsets.UTF_8)
        };
        for (byte[] data : testDatas) {
            String encodeResult = coder.encode(data);
            boolean charMatch = BASE32_VALID_REGEX.matcher(encodeResult).matches();
            Assert.assertTrue(charMatch, "编码字符串包含非法Base32字符: " + encodeResult);
        }
    }

    // ===================== decode(String) 解码测试 =====================
    @Test
    public void dataNull_decode_returnNull() {
        Base32Coder coder = getBase32Coder();
        Assert.assertNull(coder.decode((String) null));
    }

    @Test
    public void dataEmptyString_decode_returnEmptyByteArray() {
        Base32Coder coder = getBase32Coder();
        byte[] result = coder.decode("");
        Assert.assertEquals(result.length, 0);
    }

    @Test
    public void dataStandardBase32Str_decode_restoreSourceText() {
        Base32Coder coder = getBase32Coder();
        byte[] decodeBytes = coder.decode(TEST_BASE32);
        String realText = new String(decodeBytes, StandardCharsets.UTF_8);
        Assert.assertEquals(realText, "test");
    }

    @Test
    public void dataEncodeThenDecode_decode_restoreOriginalBytes() {
        Base32Coder coder = getBase32Coder();
        byte[] originBytes = "Java Base32 Crypto Demo".getBytes(StandardCharsets.UTF_8);
        String encodeStr = coder.encode(originBytes);
        byte[] decodeBytes = coder.decode(encodeStr);
        Assert.assertEquals(decodeBytes, originBytes);
    }

    @Test
    public void dataVariousByteArrays_encodeThenDecode_restoreOriginalBytes() {
        Base32Coder coder = getBase32Coder();
        byte[][] testDatas = {
                new byte[0],
                new byte[]{0x00},
                new byte[]{(byte) 0xFF},
                new byte[]{0x00, 0x01, 0x02, 0x03, 0x04},
                "ABC".getBytes(StandardCharsets.UTF_8),
                "Hello Base32!".getBytes(StandardCharsets.UTF_8),
                new byte[]{0x00, 0x7F, (byte) 0x80, (byte) 0xFF},
        };
        for (byte[] origin : testDatas) {
            String encoded = coder.encode(origin);
            byte[] decoded = coder.decode(encoded);
            Assert.assertEquals(decoded, origin);
        }
    }

    @Test
    public void dataLowercaseBase32Str_decode_restoreSourceText() {
        Base32Coder coder = getBase32Coder();
        byte[] decodeBytes = coder.decode(TEST_BASE32_LOWER);
        String realText = new String(decodeBytes, StandardCharsets.UTF_8);
        Assert.assertEquals(realText, "test");
    }

    @Test
    public void lowercaseAsciiI_decode_restoresByte() {
        Assert.assertEquals(getBase32Coder().decode("ie======"), new byte[]{0x41});
    }

    @Test(expectedExceptions = IllegalArgumentException.class)
    public void nonAsciiLetter_decode_rejectsInput() {
        getBase32Coder().decode("ıe======");
    }

    @Test
    public void dataMixedIllegalCharStr_decode_throwIllegalArgument() {
        Base32Coder coder = getBase32Coder();
        try {
            coder.decode(TEST_BASE32_DIRTY);
            Assert.fail("非法字符必须显式失败，而非静默跳过导致数据失真");
        } catch (IllegalArgumentException expected) {
            // 解码拒绝非法字符
        }
    }

    @Test
    public void dataOnlyPaddingStr_decode_returnEmptyByteArray() {
        Base32Coder coder = getBase32Coder();
        byte[] result = coder.decode("========");
        Assert.assertEquals(result.length, 0);
    }
}