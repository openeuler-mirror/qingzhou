package qingzhou.ai.impl;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.component.annotations.ReferenceCardinality;
import org.osgi.service.component.annotations.ReferencePolicy;
import qingzhou.ai.SkillCatalog;
import qingzhou.ai.SkillService;
import qingzhou.ai.ToolParameterParser;
import qingzhou.ai.ToolService;
import qingzhou.llm.Parameter;
import qingzhou.llm.Skill;
import qingzhou.llm.Tool;
import qingzhou.logger.Logger;

/**
 * 技能与工具的公共目录：收纳各模块声明的技能，并转换为大模型可用的结构。
 * <p>
 * 各 AI 入口（AiChat、Agent）都经此类取技能，避免同一套转换与重名检测各写一份。
 * 技能与工具来自任意模块，声明不完整是常态而非异常：单个条目不合法时只跳过它本身并告警，
 * 不让一处笔误导致整个 AI 能力不可用。
 */
@Component(service = SkillCatalog.class)
public class SkillCatalogImpl implements SkillCatalog {
    private final Map<SkillService, Properties> skillServices = new ConcurrentHashMap<>();

    @Reference
    private Logger logger;
    @Reference
    private ToolParameterParser toolParameterParser;

    @Reference(policy = ReferencePolicy.DYNAMIC, cardinality = ReferenceCardinality.MULTIPLE)
    public void bindSkill(SkillService skill, Map<String, Object> properties) {
        // DS 注入的是 Map，统一收敛为 Properties，供 skills() 直接随技能返回
        Properties props = new Properties();
        props.putAll(properties);
        skillServices.put(skill, props);
    }

    // OSGI 框架根据名称规则自动识别调用此方法
    public void unbindSkill(SkillService skill) {
        skillServices.remove(skill);
    }

    @Override
    public Map<Skill, Properties> skills() {
        // 保序：技能/工具列表顺序影响模型筛选结果，须可复现
        Map<Skill, Properties> skills = new LinkedHashMap<>();
        Map<String, String> toolOwners = new HashMap<>(); // 工具名 -> 声明它的类，用于跨模块重名检测
        for (Map.Entry<SkillService, Properties> entry : skillServices.entrySet()) {
            try {
                Skill skill = convertSkill(entry.getKey(), entry.getValue(), toolOwners);
                // 属性随技能一起返回：调用方据此识别来源（如 Constants.SKILL_MCP）
                if (skill != null) skills.put(skill, entry.getValue());
            } catch (Throwable t) {
                logger.warn("skip invalid skill [" + typeName(entry.getKey()) + "]: " + t.getMessage());
            }
        }
        return skills;
    }

    private Skill convertSkill(SkillService skillService, Properties skillProp, Map<String, String> toolOwners) {
        String name = text(skillProp, SkillService.SKILL_NAME);
        String description = text(skillProp, SkillService.SKILL_DESCRIPTION);
        if (name == null || description == null) {
            logger.warn("skip skill [" + typeName(skillService) + "]: missing "
                    + (name == null ? SkillService.SKILL_NAME : SkillService.SKILL_DESCRIPTION));
            return null;
        }
        return Skill.of(name, description,
                skillService::instruction,
                () -> convertTools(skillService.tools(), toolOwners));
    }

    private Collection<Tool> convertTools(Map<ToolService, Map<String, Object>> aiTools, Map<String, String> toolOwners) {
        if (aiTools == null) return Collections.emptySet();

        Collection<Tool> tools = new LinkedHashSet<>(); // 同上：工具声明顺序须稳定
        for (Map.Entry<ToolService, Map<String, Object>> entry : aiTools.entrySet()) {
            String toolTypeName = typeName(entry.getKey());
            try {
                Tool tool = convertTool(entry.getKey(), entry.getValue());

                String owner = toolOwners.putIfAbsent(tool.name(), toolTypeName);
                if (owner != null) { // 重名工具模型无法区分，保留先到者并告警
                    logger.warn("skip duplicate tool [" + tool.name() + "] of [" + toolTypeName
                            + "], already declared by [" + owner + "]");
                    continue;
                }
                tools.add(tool);
            } catch (Throwable t) {
                logger.warn("skip invalid tool [" + toolTypeName + "]: " + t.getMessage());
            }
        }
        return tools;
    }

    private Tool convertTool(ToolService toolService, Map<String, Object> toolProp) {
        String name = text(toolProp, ToolService.TOOL_NAME);
        String description = text(toolProp, ToolService.TOOL_DESCRIPTION);
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("missing " + ToolService.TOOL_NAME + " of " + typeName(toolService));
        }

        return Tool.of(name, description, parameters(toolProp), toolArgs -> {
            try {
                return toolService.invoke(toolArgs);
            } catch (Exception e) {
                // 仅回传工具名与异常概要：toolArgs 可能含业务数据，原样外泄会随 RUN_ERROR 事件到达客户端/日志
                throw new RuntimeException("tool [" + name + "] invocation failed: " + e.getMessage(), e);
            }
        });
    }

    private Parameter[] parameters(Map<String, Object> toolProp) {
        Collection<ToolParameterParser.ToolParameter> toolParameters = toolParameterParser.parse(toolProp);
        return toolParameters.stream()
                .map(p -> Parameter.of(
                        p.name,
                        p.description,
                        p.type,
                        p.required)
                )
                .toArray(Parameter[]::new);
    }

    private String text(Map<?, ?> props, String key) {
        Object value = props.get(key);
        return value == null ? null : value.toString();
    }

    // lambda 形式的工具会带上宿主类名，足以定位声明方
    private String typeName(Object service) {
        return service.getClass().getName();
    }
}
