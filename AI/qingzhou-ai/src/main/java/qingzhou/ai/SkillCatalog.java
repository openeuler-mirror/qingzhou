package qingzhou.ai;

import java.util.Map;
import java.util.Properties;

import qingzhou.llm.Skill;

public interface SkillCatalog {
    /**
     * 技能与其注册属性（属性里带来源标记，如 {@link Constants#IS_MCP_CONNECTOR}）。
     * 顺序须稳定：技能列表顺序影响模型筛选结果。
     */
    Map<Skill, Properties> skills();
}
