package qingzhou.ai.skill.registry;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import qingzhou.ai.PagedTextReader;
import qingzhou.ai.SkillService;
import qingzhou.ai.ToolService;
import qingzhou.logger.Logger;

/**
 * 技能包（zip）对应的静态技能：frontmatter 提供名称与描述，正文作为说明书；
 * 系统提示仅列出包根与一级子目录的文本文件清单，避免挤爆上下文；
 * 包内所有文本文件均可由 read-file 工具按路径按需读取（含深层目录如 API 源码）。
 */
final class SkillPackage implements SkillService {
    private static final String MANIFEST = "SKILL.md";
    private static final String READ_TOOL_SUFFIX = "-read-file";
    private static final String PARAMETER_PATH = "path";
    private static final String PARAMETER_OFFSET = "offset";
    private static final int READ_PAGE_CHARS = 8000; // 单次返回上限：文本页过大时模型无法消化，剩余部分由 offset 续读
    private static final int MAX_TOTAL_BYTES = 4 * 1024 * 1024; // 包内文本总量上限：全部驻留内存，单文件限长挡不住海量小文件
    private static final int MAX_FILES = 500; // 文本文件数上限：同时约束系统提示词中文件清单的规模
    private static final int MAX_DESCRIPTION_CHARS = 1024; // Agent Skills 规范硬上限；description 常驻系统提示词

    private final String name;
    private final String description;
    private final String instruction;
    private final Map<String, String> files;
    private final Map<ToolService, Map<String, Object>> tools;

    private SkillPackage(Manifest head, Map<String, String> files) {
        this.name = head.name;
        this.description = head.description;
        this.files = files;
        this.instruction = buildInstruction(head.body);
        this.tools = buildTools();
    }

    @Override
    public String instruction() {
        return instruction;
    }

    @Override
    public Map<ToolService, Map<String, Object>> tools() {
        return tools;
    }

    String name() {
        return name;
    }

    String description() {
        return description;
    }

    static SkillPackage load(Path zipFile, int maxBytes, Logger logger) throws IOException {
        try (ZipFile zip = new ZipFile(zipFile.toFile())) {
            Map<String, ZipEntry> entries = new TreeMap<>(); // 有序遍历，保证提示词里的文件清单稳定
            ZipEntry manifest = null;
            for (ZipEntry entry : Collections.list(zip.entries())) {
                String entryName = entry.getName();
                if (entryName.equals(MANIFEST) || entryName.endsWith("/" + MANIFEST)) {
                    if (manifest != null) throw new IllegalArgumentException("multiple " + MANIFEST + " found");
                    manifest = entry;
                }
                if (entries.put(entryName, entry) != null) {
                    logger.warn("duplicate zip entry [" + entryName + "] in " + zipFile.getFileName() + ", last one wins");
                }
            }
            if (manifest == null) throw new IllegalArgumentException(MANIFEST + " not found");

            byte[] manifestBytes = read(zip, manifest, maxBytes);
            if (manifestBytes == null) {
                throw new IllegalArgumentException(MANIFEST + " exceeds " + maxBytes + " bytes");
            }
            Manifest head = new Manifest(new String(manifestBytes, StandardCharsets.UTF_8));
            // 名称会拼进工具名，OpenAI 函数名只允许字母、数字、下划线与连字符
            if (!head.name.matches("[A-Za-z0-9_-]{1,50}")) {
                throw new IllegalArgumentException("name must match [A-Za-z0-9_-]{1,50}: " + head.name);
            }

            String manifestName = manifest.getName();
            String root = manifestName.substring(0, manifestName.lastIndexOf('/') + 1);
            Map<String, String> files = new LinkedHashMap<>();
            int totalBytes = manifestBytes.length;
            for (Map.Entry<String, ZipEntry> entry : entries.entrySet()) {
                String entryName = entry.getKey();
                if (!entryName.startsWith(root) || entryName.equals(manifestName)) continue;

                String relative = entryName.substring(root.length());
                if (relative.isEmpty() || relative.endsWith("/")) continue;
                if (relative.substring(relative.lastIndexOf('/') + 1).startsWith(".")) continue; // 隐藏文件不入清单

                byte[] content = read(zip, entry.getValue(), maxBytes);
                if (content == null) {
                    throw new IllegalArgumentException(relative + " exceeds " + maxBytes + " bytes");
                }
                totalBytes += content.length;
                if (totalBytes > MAX_TOTAL_BYTES) {
                    throw new IllegalArgumentException("package exceeds " + MAX_TOTAL_BYTES + " bytes in total");
                }
                String text = new String(content, StandardCharsets.UTF_8);
                if (text.isEmpty()) continue;
                if (text.indexOf('\u0000') >= 0 || text.indexOf('\uFFFD') >= 0) {
                    // GBK 等非 UTF-8 文本按 UTF-8 解码必出替换符；静默消失无法排查，须留痕
                    logger.warn("skip binary or non-UTF-8 file [" + relative + "] in " + zipFile.getFileName());
                    continue;
                }
                if (files.size() >= MAX_FILES) {
                    throw new IllegalArgumentException("package exceeds " + MAX_FILES + " files");
                }
                files.put(relative, text);
            }
            return new SkillPackage(head, files);
        }
    }

    private String buildInstruction(String body) {
        StringBuilder instruction = new StringBuilder(body);
        instruction.append("\n\n需要参考其他文档时，调用工具 ").append(name).append(READ_TOOL_SUFFIX)
                .append(" 按路径读取（单次最多 ").append(READ_PAGE_CHARS).append(" 字符，未读完用 ").append(PARAMETER_OFFSET).append(" 续读）。")
                .append("包根与一级子目录文件如下，深层文件（如 API 源码）未列出但可按需读取：");
        files.forEach((path, text) -> {
            if (path.indexOf('/', path.indexOf('/') + 1) < 0) {
                instruction.append("\n- ").append(path).append("（").append(text.length()).append(" 字符）");
            }
        });
        return instruction.toString();
    }

    private Map<ToolService, Map<String, Object>> buildTools() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put(ToolService.TOOL_NAME, name + READ_TOOL_SUFFIX);
        properties.put(ToolService.TOOL_DESCRIPTION, "读取本技能包内的参考文档；" + PARAMETER_PATH + " 为相对路径，含未在文件列表中列出的深层文件");
        properties.put(ToolService.PARAMETER_NAME + ".1", PARAMETER_PATH);
        properties.put(ToolService.PARAMETER_DESCRIPTION + ".1", "参考文档的相对路径");
        properties.put(ToolService.PARAMETER_REQUIRED + ".1", "true");
        properties.put(ToolService.PARAMETER_TYPE + ".1", "string");
        properties.put(ToolService.PARAMETER_NAME + ".2", PARAMETER_OFFSET);
        properties.put(ToolService.PARAMETER_DESCRIPTION + ".2", "起始字符位置，默认 0；返回内容末尾会给出下次续读的 " + PARAMETER_OFFSET);
        properties.put(ToolService.PARAMETER_REQUIRED + ".2", "false");
        properties.put(ToolService.PARAMETER_TYPE + ".2", "integer");
        return Collections.singletonMap(this::readFile, properties);
    }

    private String readFile(Map<String, Object> args) {
        String content = files.get(args.get(PARAMETER_PATH));
        if (content == null) {
            throw new IllegalArgumentException("unknown file: " + args.get(PARAMETER_PATH));
        }
        return PagedTextReader.readPage(content, args.get(PARAMETER_OFFSET), READ_PAGE_CHARS, PARAMETER_OFFSET);
    }

    // 读到 limit 字节仍未结束时返回 null，防止压缩包内声明的大小与实际内容不符
    private static byte[] read(ZipFile zip, ZipEntry entry, int limit) throws IOException {
        try (InputStream in = zip.getInputStream(entry)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) != -1) {
                if (out.size() + count > limit) return null;
                out.write(buffer, 0, count);
            }
            return out.toByteArray();
        }
    }

    // frontmatter 仅取 name/description，其余键忽略；支持行内值与块标量（>/|），正文为第二个 --- 之后的全部内容
    private static final class Manifest {
        private final String name;
        private final String description;
        private final String body;

        private Manifest(String text) {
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
}
