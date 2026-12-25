package qingzhou.ai.skill.registry;

import java.util.Arrays;

class Manifest {
    static final String MANIFEST = "SKILL.md";
    private static final int MAX_DESCRIPTION_CHARS = 1024; // Agent Skills 规范硬上限；description 常驻系统提示词

    final String name;
    final String description;
    final String body;

    Manifest(String text) {
        if (text.startsWith("\uFEFF")) text = text.substring(1); // Windows 记事本等写入的 UTF-8 BOM
        String[] lines = text.split("\\R", -1);
        if (!"---".equals(lines[0].trim())) {
            throw new IllegalArgumentException("missing frontmatter in " + MANIFEST);
        }
        int end = 1;
        while (end < lines.length && !"---".equals(lines[end].trim())) end++;
        if (end >= lines.length) throw new IllegalArgumentException("unclosed frontmatter in " + MANIFEST);

        String name = null;
        String description = null;
        int i = 1;
        while (i < end) {
            String line = lines[i];
            int colon = line.indexOf(':');
            if (colon <= 0) {
                i++;
                continue;
            }
            String key = line.substring(0, colon).trim();
            if (!key.equals("name") && !key.equals("description")) {
                i++;
                continue;
            }

            String value = line.substring(colon + 1).trim();
            if (value.matches("[>|][+-]?")) {
                // 块标量：后续缩进行（含空行）属于值，Claude 官方示例的多行 description 常用此写法
                int from = i + 1;
                while (i + 1 < end && (lines[i + 1].trim().isEmpty()
                        || Character.isWhitespace(lines[i + 1].charAt(0)))) i++;
                value = joinBlock(lines, from, i + 1, value.startsWith(">"));
            } else if (value.length() > 1 && (value.startsWith("\"") && value.endsWith("\"")
                    || value.startsWith("'") && value.endsWith("'"))) {
                value = value.substring(1, value.length() - 1);
            }
            if (key.equals("name")) name = value;
            else description = value;
            i++;
        }
        if (name == null || description == null || description.isEmpty()) {
            throw new IllegalArgumentException("missing name or description in " + MANIFEST);
        }
        if (description.length() > MAX_DESCRIPTION_CHARS) {
            throw new IllegalArgumentException("description exceeds " + MAX_DESCRIPTION_CHARS + " characters");
        }
        this.name = name;
        this.description = description;
        this.body = String.join("\n", Arrays.copyOfRange(lines, end + 1, lines.length)).trim();
    }

    // 简化的块标量拼接：剥公共缩进；> 折叠为空格、| 保留换行；chomping 指示符统一按 trim 处理，描述场景足够
    private static String joinBlock(String[] lines, int from, int to, boolean folded) {
        int indent = Integer.MAX_VALUE;
        for (int i = from; i < to; i++) {
            String line = lines[i];
            if (line.trim().isEmpty()) continue;
            int lead = 0;
            while (lead < line.length() && Character.isWhitespace(line.charAt(lead))) lead++;
            indent = Math.min(indent, lead);
        }
        if (indent == Integer.MAX_VALUE) indent = 0;

        StringBuilder joined = new StringBuilder();
        for (int i = from; i < to; i++) {
            String line = lines[i];
            String stripped = line.substring(Math.min(indent, line.length()));
            if (folded) {
                if (stripped.trim().isEmpty()) {
                    joined.append('\n');
                } else {
                    if (joined.length() > 0 && joined.charAt(joined.length() - 1) != '\n') joined.append(' ');
                    joined.append(stripped.trim());
                }
            } else {
                if (joined.length() > 0) joined.append('\n');
                joined.append(stripped);
            }
        }
        return joined.toString().trim();
    }
}
