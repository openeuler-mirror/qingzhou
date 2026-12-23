package qingzhou.ai.skill.registry;

import java.util.*;

import qingzhou.ai.*;

/**
 * 技能包（zip 或目录）对应的静态技能：frontmatter 提供名称与描述，正文作为说明书；
 * 系统提示仅列出包根与一级子目录的文本文件清单，避免挤爆上下文；
 * 包内所有文本文件均可由 read-file 工具按路径按需读取（含深层目录如 API 源码）。
 */
final class SkillPackage implements SkillService {
    private static final String READ_TOOL_SUFFIX = "-read-file";
    private static final String PARAMETER_PATH = "path";
    private static final String PARAMETER_OFFSET = "offset";
    private static final int READ_PAGE_CHARS = 8000; // 单次返回上限：文本页过大时模型无法消化，剩余部分由 offset 续读

    private final Manifest head;
    private final Map<String, String> files;

    private volatile String instruction;
    private volatile Map<ToolService, Map<String, Object>> tools;

    SkillPackage(Manifest head, Map<String, String> files) {
        this.head = head;
        this.files = files;
    }

    String name() {
        return head.name;
    }

    String description() {
        return head.description;
    }

    @Override
    public String instruction() {
        if (instruction == null) {
            synchronized (this) {
                if (instruction == null) {
                    instruction = buildInstruction(head.body);
                }
            }
        }
        return instruction;
    }

    @Override
    public Map<ToolService, Map<String, Object>> tools() {
        if (tools == null) {
            synchronized (this) {
                if (tools == null) {
                    tools = buildTools();
                }
            }
        }
        return tools;
    }

    private String buildInstruction(String body) {
        StringBuilder instruction = new StringBuilder(body);
        instruction.append("\n\n需要参考其他文档时，调用工具 ").append(name()).append(READ_TOOL_SUFFIX)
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
        properties.put(ToolService.TOOL_NAME, name() + READ_TOOL_SUFFIX);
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
}
