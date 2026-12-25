package qingzhou.ai.impl;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.ai.SkillService;
import qingzhou.llm.Skill;
import qingzhou.logger.Logger;

/**
 * 目录顺序用例：技能列表顺序影响模型筛选，须与绑定顺序、哈希桶无关
 */
public class SkillCatalogImplTest {

    @Test
    public void skillsAreOrderedByNameRegardlessOfBindOrder() throws Exception {
        SkillCatalogImpl catalog = newCatalog();
        bind(catalog, "zeta");
        bind(catalog, "alpha");
        bind(catalog, "mid");

        Assert.assertEquals(names(catalog), java.util.Arrays.asList("alpha", "mid", "zeta"));

        // 反序重建目录，结果仍一致
        SkillCatalogImpl reversed = newCatalog();
        bind(reversed, "mid");
        bind(reversed, "alpha");
        bind(reversed, "zeta");
        Assert.assertEquals(names(reversed), names(catalog));
    }

    @Test
    public void invalidSkillIsSkippedWithoutBreakingOthers() throws Exception {
        SkillCatalogImpl catalog = newCatalog();
        bind(catalog, "good");
        catalog.bindSkill(new SkillService() {
        }, new HashMap<>()); // 缺 name/description

        Assert.assertEquals(names(catalog), java.util.Collections.singletonList("good"));
    }

    private static List<String> names(SkillCatalogImpl catalog) {
        List<String> names = new ArrayList<>();
        for (Skill skill : catalog.skills().keySet()) names.add(skill.name());
        return names;
    }

    private static void bind(SkillCatalogImpl catalog, String name) {
        Map<String, Object> properties = new HashMap<>();
        properties.put(SkillService.SKILL_NAME, name);
        properties.put(SkillService.SKILL_DESCRIPTION, "描述 " + name);
        catalog.bindSkill(new SkillService() {
        }, properties);
    }

    private static SkillCatalogImpl newCatalog() throws Exception {
        SkillCatalogImpl catalog = new SkillCatalogImpl();
        setField(catalog, "logger", stub(Logger.class));
        setField(catalog, "toolParameterParser", new ToolParameterParserImpl());
        return catalog;
    }

    private static void setField(Object target, String fieldName, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static <T> T stub(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(SkillCatalogImplTest.class.getClassLoader(),
                new Class<?>[]{type}, (proxy, method, args) -> {
                    if (method.getName().startsWith("is") && method.getReturnType() == boolean.class) return false;
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("equals".equals(method.getName())) return args != null && args.length > 0 && proxy == args[0];
                    if ("toString".equals(method.getName())) return "stub";
                    return null;
                }));
    }
}