package qingzhou.docs.impl;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Reference;
import qingzhou.ai.SkillService;
import qingzhou.ai.ToolService;
import qingzhou.common.Configs;

/**
 * 平台文档的 AI 出口：只注入文档清单与每篇摘要，原文由 {@link #READ_TOOL} 按需分页读取，
 * 避免把整个 docs 目录塞进系统提示挤占上下文。
 */
@Component(configurationPid = "qingzhou-docs", configurationPolicy = ConfigurationPolicy.REQUIRE,
        property = {
                SkillService.SKILL_NAME + "=平台知识",
                SkillService.SKILL_DESCRIPTION + "=当用户意图涉及轻舟平台的理解与使用时，激活本技能。适用场景包括但不限于：" +
                        "平台设计理念、整体架构、核心特性与功能、适用范围；平台目录结构、服务接口、前后端分离部署；平台 API 以及轻舟应用开发规范相关查询。"})
public class PlatformDocsSkill implements SkillService {
    private static final String READ_TOOL = "platform-docs-read";
    private static final String PARAMETER_DOC = "name";
    private static final String PARAMETER_OFFSET = "offset";
    private static final int READ_PAGE_CHARS = 8000; // 单次返回上限：文本页过大时模型无法消化，剩余部分由 offset 续读

    @Reference
    private DocsImpl docs;

    private int summaryChars;

    @Activate
    public void init(Map<String, String> config) {
        summaryChars = (int) new Configs(config).between("summary_chars", 50, 2000, 300);
    }

    @Override
    public String instruction() {
        Set<String> names = docs.names();
        if (names.isEmpty()) return null; // 没有可用文档时只保留技能描述，不编造内容

        StringBuilder instruction = new StringBuilder("轻舟平台文档清单（共 ").append(names.size()).append(" 篇）。");
        instruction.append("答复涉及平台接口、配置或部署步骤时以文档原文为准：先调用工具 ").append(READ_TOOL)
                .append(" 读取（").append(PARAMETER_DOC).append(" 为文档名，").append(PARAMETER_OFFSET)
                .append(" 为起始字符，默认 0，单次最多 ").append(READ_PAGE_CHARS).append(" 字符）。");
        for (String name : names) {
            String text = docs.text(name);
            instruction.append("\n- ").append(name).append("（").append(text.length()).append(" 字符）：").append(summary(text));
        }
        return instruction.toString();
    }

    @Override
    public Map<ToolService, Map<String, Object>> tools() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put(ToolService.TOOL_NAME, READ_TOOL);
        properties.put(ToolService.TOOL_DESCRIPTION,
                "读取轻舟平台文档原文；" + PARAMETER_DOC + " 取自文档清单，" + PARAMETER_OFFSET + " 为起始字符位置，默认 0");
        properties.put(ToolService.PARAMETER_NAME + ".1", PARAMETER_DOC);
        properties.put(ToolService.PARAMETER_DESCRIPTION + ".1", "文档名，须与清单中的名称完全一致");
        properties.put(ToolService.PARAMETER_REQUIRED + ".1", "true");
        properties.put(ToolService.PARAMETER_TYPE + ".1", "string");
        properties.put(ToolService.PARAMETER_NAME + ".2", PARAMETER_OFFSET);
        properties.put(ToolService.PARAMETER_DESCRIPTION + ".2", "起始字符位置，默认 0；返回内容末尾会给出下次续读的 " + PARAMETER_OFFSET);
        properties.put(ToolService.PARAMETER_REQUIRED + ".2", "false");
        properties.put(ToolService.PARAMETER_TYPE + ".2", "integer");
        return Collections.singletonMap(this::readDoc, properties);
    }

    // 摘要压成一行：清单里每篇只占一行，正文换行会把提示词打散
    private String summary(String text) {
        String oneLine = text.replaceAll("\\R+", " ").trim();
        return oneLine.length() <= summaryChars ? oneLine : oneLine.substring(0, summaryChars) + "…";
    }

    private String readDoc(Map<String, Object> args) {
        Object docName = args.get(PARAMETER_DOC);
        String content = docs.text(docName == null ? null : docName.toString().trim());
        if (content == null) throw new IllegalArgumentException("unknown doc: " + docName);

        int offset = args.get(PARAMETER_OFFSET) == null ? 0 : Integer.parseInt(args.get(PARAMETER_OFFSET).toString().trim());
        if (offset < 0 || offset >= content.length()) {
            throw new IllegalArgumentException("offset must be in [0, " + content.length() + "): " + offset);
        }

        int end = Math.min(content.length(), offset + READ_PAGE_CHARS);
        return end < content.length()
                ? content.substring(offset, end) + "\n\n[已返回字符 " + offset + "~" + end + "，共 " + content.length()
                + "，续读请传 " + PARAMETER_OFFSET + "=" + end + "]"
                : content.substring(offset, end);
    }
}
