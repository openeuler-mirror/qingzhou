package qingzhou.llm.impl;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import qingzhou.llm.ChatModel;
import qingzhou.llm.Skill;

class ModelSkillMatcher implements SkillMatcher {
    private static final String NONE = "NONE";
    private final ChatModel selectionModel;

    ModelSkillMatcher(ChatModel selectionModel) {
        this.selectionModel = selectionModel;
    }

    @Override
    public Collection<Skill> match(Collection<Skill> candidates, String message, String context) {
        StringBuilder prompt = new StringBuilder("以下是可用技能列表，根据用户问题判断应使用哪些技能（可多选、可不选），仅输出技能名称列表（逗号分隔），都不适用则输出 " + NONE + "：");
        for (Skill skill : candidates) {
            prompt.append("\n- ").append(skill.name()).append("：").append(skill.description());
        }
        if (context != null && !context.isEmpty()) {
            // 追问/延续（如“下一页”“继续”“第2页”）单看本轮文本判不出技能，须借上文；但最终以本轮问题为准，明显转话题不沿用旧技能
            prompt.append("\n最近对话上下文（仅用于理解追问或延续，判断以用户本轮问题为准；用户明显转换话题时不要沿用旧技能）：\n").append(context);
        }
        prompt.append("\n用户问题：").append(message);

        List<Skill> matched = new ArrayList<>();
        String answer = selectionModel.chat(prompt.toString());
        if (answer != null) {
            // 按完整 token 精确匹配而非子串：技能名是通用词（如 "sql"）或恰为 "NONE" 时，子串匹配会误激活
            for (String token : answer.split("[,，\\s]+")) {
                if (token.isEmpty() || NONE.equalsIgnoreCase(token)) continue;
                for (Skill skill : candidates) {
                    if (skill.name().equals(token) && !matched.contains(skill)) {
                        matched.add(skill);
                    }
                }
            }
        }
        return matched;
    }
}
