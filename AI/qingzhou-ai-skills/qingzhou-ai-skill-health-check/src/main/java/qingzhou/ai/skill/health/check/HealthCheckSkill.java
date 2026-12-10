package qingzhou.ai.skill.health.check;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import qingzhou.ai.SkillService;
import qingzhou.ai.ToolService;
import qingzhou.http.server.HttpServer;
import qingzhou.json.Json;
import qingzhou.store.StoreFactory;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 巡检技能：注入巡检报告的结构与风格要求，并挂载一个保存工具，把模型生成的 HTML 报告存进 Store。
 * 巡检动作由「执行操作」技能提供，指标元数据也由该技能的模块详情工具给出，本技能不再重复描述采集细节。
 */
@Component(property = {
        SkillService.SKILL_NAME + "=健康检查",
        SkillService.SKILL_DESCRIPTION + "=当用户意图涉及对平台资源进行性能监控、健康检查时激活此技能。具体激活场景包括但不限于：" +
                "系统巡检、健康检查或状态诊断；查看或汇报当前的资源使用情况；生成一份结构化的 HTML 巡检报告。"})
public class HealthCheckSkill implements SkillService {
    static final String STORE_NAME = "qingzhou-ai-inspection-report";
    static final String PATH = "/ai/inspection/report";

    private static final String TOOL_NAME = "save_inspection_report";
    private static final String PARAMETER_CONTENT = "content";

    private static final String INSTRUCTION = "操作指令：\n" +
            "遍历所选应用下具有 监视 monitor 操作的模块并调用该操作，返回数据作为本次巡检的素材；\n" +
            "该操作返回的是模块状态快照，数值指标与阈值判定以字段声明的 numeric 标记为准，文本字段不要当作度量值。\n" +
            "一、结构：报告头（标题、生成时间、巡检范围）→ 巡检概览（总规模一句、异常统计、应用清单表）→ 异常与告警（仅当存在异常或关注项时出现，" +
            "逐条给出应用、模块、指标、当前值、判定、依据）→ 巡检明细（按应用、模块、指标分组三级展开，逐项给出指标名称、字段、当前值与判定）→ " +
            "结论与建议 → 页脚。章节只按此顺序出现，不增不减，空章节不占位。\n" +
            "二、判定：按指标自身的语义和常识判断是否异常，分正常、关注、异常三档，不自造更多档位。判得准就打标，判不准就不打标，" +
            "不确定的指标按正常处理并在依据里说明不确定的原因，不要把没把握的猜测写成结论。每条判定后面跟一句依据，" +
            "写明当前值以及判断所参照的东西（容量上限、同类指标对比、该指标的常见量级等）。\n" +
            "三、风格：浅色页面背景 #f7f9f8，白色卡片、16px 圆角、淡阴影，主色 #4a9d7c，标题 #2c3e35，正文 #5a6b62，边框 #e2ebe6，" +
            "无衬线中文字体，留白克制；状态色只用正常 #4a9d7c、关注 #d99a2b、异常 #d9534f 三种，不用深色底与大色块。\n" +
            "四、结论与建议：先用一句话给整体结论，说明几个应用异常、几个关注；建议只针对依据充分的异常项，指明具体应用与模块和可执行的处置方向，" +
            "不写空泛套话；找不到依据充分的问题时，可以不给建议，本节只保留结论，不要为了凑内容编造问题。\n" +
            "五、指标名称、说明、分组、图表类型取自模块详情工具返回的字段清单，numeric 为 false 的字段按文本指标展示。\n" +
            "六、报告完成后调用 " + TOOL_NAME + " 保存全文，把返回的 path 写成 markdown 链接告知用户，形如 [查看巡检报告](path)，" +
            "让对话里的地址可以直接点开；不要在回复中重复粘贴报告内容。";

    @Reference
    private StoreFactory storeFactory;
    @Reference
    private Json json;
    @Reference
    private HttpServer httpServer;

    @Override
    public String instruction() {
        return INSTRUCTION;
    }

    @Override
    public Map<ToolService, Map<String, Object>> tools() {
        return Collections.singletonMap(this::saveReport, toolProperties());
    }

    private String saveReport(Map<String, Object> toolArgs) throws Exception {
        Object content = toolArgs == null ? null : toolArgs.get(PARAMETER_CONTENT);
        if (content == null || content.toString().trim().isEmpty()) {
            throw new IllegalArgumentException(PARAMETER_CONTENT + " 不能为空，须传入完整的 HTML 报告");
        }

        String id = UUID.randomUUID().toString().replace("-", "");
        storeFactory.getStore(STORE_NAME).put(id, content.toString());

        Map<String, Object> saved = new LinkedHashMap<>();
        saved.put("id", id);
        // 带上全站挂载前缀：模型会把该地址写进聊天回复，浏览器按站点根解析，缺前缀会 404
        saved.put("path", urlOf(httpServer.getContextPath(), id));
        return json.toJson(saved);
    }

    private static Map<String, Object> toolProperties() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put(ToolService.TOOL_NAME, TOOL_NAME);
        properties.put(ToolService.TOOL_DESCRIPTION, "保存巡检报告，返回文档 id。报告内容须已按巡检要求生成完毕，一次巡检只调用一次。");
        properties.put(ToolService.PARAMETER_NAME + ".1", PARAMETER_CONTENT);
        properties.put(ToolService.PARAMETER_DESCRIPTION + ".1", "完整的 HTML 巡检报告文本：单文件、样式内联、无外部依赖。");
        properties.put(ToolService.PARAMETER_REQUIRED + ".1", "true");
        properties.put(ToolService.PARAMETER_TYPE + ".1", "string");
        return Collections.unmodifiableMap(properties);
    }


    /**
     * 报告对外的访问地址。contextPath 取 {@code HttpServer.getContextPath()} 的归一化值：
     * 空串表示未启用挂载点，否则形如 {@code /qingzhou} 且不带尾斜杠，故直接拼接即可。
     * <p>
     * 带前缀是必要的：报告地址会由模型写进聊天回复，浏览器按站点根解析，缺前缀就会 404。
     */
    static String urlOf(String contextPath, String id) {
        return contextPath + PATH + "/" + id;
    }

    // 从请求路径取报告 id；路径形态不符或 id 非法返回 null，由调用方决定如何响应
    static String idOf(String requestPath) {
        if (requestPath == null || !requestPath.startsWith(PATH + "/")) return null;
        return requestPath.substring(PATH.length() + 1);
    }
}
