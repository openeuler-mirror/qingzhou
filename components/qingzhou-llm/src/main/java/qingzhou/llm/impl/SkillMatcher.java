package qingzhou.llm.impl;

import java.util.Collection;

import qingzhou.llm.Skill;

/**
 * 技能匹配策略：从候选技能中选出本次对话应激活的技能。
 */
public interface SkillMatcher {
    /**
     * @param context 最近对话上下文，用于判别追问/延续（如“第2页”），可为 null；判断仍以本轮 message 为准
     */
    Collection<Skill> match(Collection<Skill> candidates, String message, String context);
}
