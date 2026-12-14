package qingzhou.ai;

/**
 * 分页文本读取器：供各技能挂载的「读原文」工具复用，按 offset 读取一页，未读完时在页尾追加续读提示。
 * 统一处理 offset 解析、边界校验，并在页首、页尾对齐 UTF-16 代理对，避免把 emoji 等增补字符截断成乱码。
 */
public final class PagedTextReader {
    private PagedTextReader() {
    }

    /**
     * 从 {@code content} 中截取一页。{@code offsetArg} 为工具传入的 offset 参数，缺省按 0 处理；
     * {@code pageChars} 为单页字符上限；{@code offsetParam} 为参数名，用于异常信息与续读提示。
     */
    public static String readPage(String content, Object offsetArg, int pageChars, String offsetParam) {
        int length = content.length();
        int offset = parseOffset(offsetArg, length, offsetParam);
        // 页首对齐：offset 落在低代理项上时回退到其高代理项，保证从完整字符开始
        if (offset > 0 && Character.isLowSurrogate(content.charAt(offset))) {
            offset--;
        }
        int end = Math.min(length, offset + pageChars);
        // 页尾对齐：end 落在代理对中间时前进一个字符带上低代理项，避免返回半个字符
        if (end < length && Character.isHighSurrogate(content.charAt(end - 1))
                && Character.isLowSurrogate(content.charAt(end))) {
            end++;
        }
        String page = content.substring(offset, end);
        return end < length
                ? page + "\n\n[已返回字符 " + offset + "~" + end + "，共 " + length
                + "，续读请传 " + offsetParam + "=" + end + "]"
                : page;
    }

    // offset 缺省为 0；非整数或越界统一以 IllegalArgumentException 拒绝，方便上层定位
    private static int parseOffset(Object offsetArg, int length, String offsetParam) {
        if (offsetArg == null) return 0;
        String raw = offsetArg.toString().trim();
        int offset;
        try {
            offset = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(offsetParam + " must be an integer, got: " + raw);
        }
        if (offset < 0 || offset >= length) {
            throw new IllegalArgumentException(offsetParam + " must be in [0, " + length + "): " + offset);
        }
        return offset;
    }
}
