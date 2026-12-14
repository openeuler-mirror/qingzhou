package qingzhou.crypto.impl;

import qingzhou.crypto.Base32Coder;

class Base32CoderImpl implements Base32Coder {
    // 编码表
    private static final String CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

    @Override
    public String encode(byte[] data) {
        if (data == null) return null;

        StringBuilder result = new StringBuilder();
        int buffer = 0;
        int bits = 0;

        for (byte b : data) {
            buffer = (buffer << 8) | (b & 0xFF);
            bits += 8;

            while (bits >= 5) {
                int index = (buffer >> (bits - 5)) & 31;
                result.append(CHARS.charAt(index));
                bits -= 5;
            }
        }

        // 处理剩余位
        if (bits > 0) {
            buffer <<= (5 - bits);
            result.append(CHARS.charAt(buffer & 31));
        }

        // 添加填充
        while (result.length() % 8 != 0) {
            result.append('=');
        }

        return result.toString();
    }

    @Override
    public byte[] decode(String data) {
        if (data == null) return null;
        data = data.replace("=", "");
        if (data.isEmpty()) return new byte[0];

        // 长度无法对应整字节（余数 1/3/6）属非法输入，显式拒绝，绝不静默截断失真
        int mod = data.length() % 8;
        if (mod == 1 || mod == 3 || mod == 6) {
            throw new IllegalArgumentException("illegal Base32 length: " + data.length());
        }

        int byteLen = data.length() * 5 / 8;
        byte[] result = new byte[byteLen];

        int buffer = 0;
        int bits = 0;
        int index = 0;

        for (char c : data.toCharArray()) {
            int value = c >= 'a' && c <= 'z' ? c - 'a' : CHARS.indexOf(c);
            if (value < 0) throw new IllegalArgumentException("illegal Base32 character: " + c);

            buffer = (buffer << 5) | value;
            bits += 5;

            if (bits >= 8) {
                result[index++] = (byte) (buffer >> (bits - 8));
                bits -= 8;
            }
        }

        return result;
    }
}